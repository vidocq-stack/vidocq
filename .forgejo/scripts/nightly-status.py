#!/usr/bin/env python3
"""The verdicts of the nightly build (nightly.yml) that no gate reads, recorded as commit statuses of its commit.

    nightly-status.py tests <outcome>        `nightly / tests`: the outcome of the build-and-test step (success or
                                             failure; another outcome records nothing). It is the code verdict, apart
                                             from the gates that depend on the date (dependency gate, image scan),
                                             for an incremental nightly to read later. No gate reads it yet.
    nightly-status.py sonar <report-task>    `nightly / sonar`: the quality gate of the analysis of main whose
                                             report-task.txt the scanner wrote. The gate of main is a report: a
                                             pull request already passed a blocking analysis, and a release does not
                                             wait on main's gate. Writes red=, gate= and summary= to GITHUB_OUTPUT,
                                             for the Slack alert of a red gate.

Neither ever fails: a status that could not be read or posted is a warning. The forge is read from GITHUB_SERVER_URL,
GITHUB_REPOSITORY, GITHUB_SHA and GITHUB_RUN_NUMBER, with the token STATUS_TOKEN; SonarQube from SONAR_HOST_URL and
SONAR_TOKEN.
"""
import collections
import json
import os
import sys
import urllib.parse
import urllib.request

DESCRIPTION_MAX = 140  # the forge keeps a short description; longer ones are cut here, not refused there

Verdict = collections.namedtuple("Verdict", "state red gate summary url")


def post(context, state, description, env=None, send=None):
    """Sets the status context of the run's commit; True when the forge took it."""
    env = os.environ if env is None else env
    server = env["GITHUB_SERVER_URL"].rstrip("/")
    repository = env["GITHUB_REPOSITORY"]
    body = {"context": context, "state": state, "description": description[:DESCRIPTION_MAX],
            "target_url": "%s/%s/actions/runs/%s" % (server, repository, env.get("GITHUB_RUN_NUMBER", ""))}
    request = urllib.request.Request("%s/api/v1/repos/%s/statuses/%s" % (server, repository, env["GITHUB_SHA"]),
                                     data=json.dumps(body).encode(), method="POST",
                                     headers={"Authorization": "token " + env.get("STATUS_TOKEN", ""),
                                              "Content-Type": "application/json"})
    try:
        (send or (lambda r: urllib.request.urlopen(r, timeout=30).close()))(request)
    except Exception as e:  # a status is a record, never a verdict of the run
        print("::warning::the commit status %s could not be posted (%s)" % (context, type(e).__name__))
        return False
    print("%s: %s (%s)" % (context, state, body["description"]))
    return True


def sonar_client():
    host = os.environ.get("SONAR_HOST_URL", "").rstrip("/")
    token = os.environ.get("SONAR_TOKEN", "")

    def sonar(path):
        request = urllib.request.Request(host + path, headers={"Authorization": "Bearer " + token})
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)
    return sonar


def sonar_gate(report_task, sonar):
    """The quality gate of the analysis report_task names, as a Verdict. Anything but a green gate is red."""
    try:
        with open(report_task, encoding="utf-8") as file:
            task = dict(line.rstrip("\n").split("=", 1) for line in file if "=" in line)
    except OSError:
        return Verdict("warning", True, "NONE", "no analysis of main: the scanner wrote no report", "")
    url = task.get("dashboardUrl", "")
    try:
        ce = sonar("/api/ce/task?id=" + urllib.parse.quote(task.get("ceTaskId", "")))["task"]
        if ce.get("status") != "SUCCESS":
            return Verdict("warning", True, "NONE", "SonarQube did not process the analysis of main (%s)"
                           % ce.get("status", "unknown"), url)
        gate = sonar("/api/qualitygates/project_status?analysisId="
                     + urllib.parse.quote(ce["analysisId"]))["projectStatus"]
    except Exception as e:  # the gate of main is a report: an unreadable one is said, not raised
        return Verdict("warning", True, "NONE", "the quality gate of main could not be read (%s)"
                       % type(e).__name__, url)
    name = gate.get("status", "NONE")
    if name == "OK":
        return Verdict("success", False, name, "quality gate of main passed", url)
    failed = ["%s %s" % (c.get("metricKey"), c.get("actualValue", "?"))
              for c in gate.get("conditions", []) if c.get("status") == "ERROR"]
    return Verdict("failure", True, name, "quality gate of main %s%s" % (name, (": " + ", ".join(failed))
                                                                         if failed else ""), url)


def main(argv):
    if len(argv) != 3 or argv[1] not in ("tests", "sonar"):
        print(__doc__)
        return 2
    if argv[1] == "tests":
        state = {"success": "success", "failure": "failure"}.get(argv[2])
        if state:
            post("nightly / tests", state, "build and tests of the whole reactor, vidocq-incubator/ left out: "
                 + ("passed" if state == "success" else "failed"))
        return 0
    verdict = sonar_gate(argv[2], sonar_client())
    print(("::warning title=SonarQube gate of main::%s (a report: the release does not wait on it) %s"
           if verdict.red else "%s %s") % (verdict.summary, verdict.url))
    post("nightly / sonar", verdict.state, verdict.summary)
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as out:
        out.write("red=%s\ngate=%s\nsummary=%s\n" % (str(verdict.red).lower(), verdict.gate,
                                                     verdict.summary.replace("\n", " ")))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
