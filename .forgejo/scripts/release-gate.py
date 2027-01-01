#!/usr/bin/env python3
"""Fails unless the whole build and every TCK passed on the commit a release is about to publish.

The release (release.yml, through release.sh of Vidocq/ci) builds with -DskipTests: it trusts the runs before it. Those
are the nightly (nightly.yml: the whole reactor and every test) and the TCKs (tck-nightly.yml: every component), and a
push build of main (ci.yml) runs only the tests of what a push changed. So a release needs a successful run of each of
the two on the very commit it publishes, scheduled or dispatched by hand (Actions, run workflow, on main). A successful
nightly means that its build and tests (vidocq-incubator/ left out, as the release leaves it out), its dependency gate,
its deploy and the Trivy scan of its images passed. The SonarQube quality gate of main is not part of it since
2027-01-01: every pull request passed a blocking analysis, and the nightly reports main's gate (the commit status
`nightly / sonar` and a Slack alert) without failing.

One exception: a commit whose changes since the nearest commit with both runs green touch only the build tooling (the
CLI, the tooling library and the Maven plugin), the documentation and the Markdown files, and this gate. None of them
ships inside an application, no TCK runs them, and the push build of that commit ran their tests and those of every
project that depends on them: it must be green too. A change anywhere else needs both runs again.

    release-gate.py <commit sha>        reads <server>/api/v1/repos/<repository>/actions/runs, with GITHUB_SERVER_URL,
                                        GITHUB_REPOSITORY and, when set, GATE_TOKEN
    release-gate.py <sha> <runs.json>   reads the runs from a file (a saved answer of that API), for a local check

When RELEASE_GATE_RECEIPT is set, record the input and the successful run numbers used by this decision there.
"""
import http.client
import json
import os
import subprocess
import sys
import urllib.request

REQUIRED = {"nightly.yml": "Nightly build", "tck-nightly.yml": "TCK nightly"}
PUSH_BUILD = "ci.yml"
# The projects a release may carry past its green base: build tooling, never in an application.
TOOLING = ("vidocq-runtime/vidocq-runtime-cli/", "vidocq-runtime/vidocq-runtime-tooling/",
           "vidocq-runtime/vidocq-runtime-maven-plugin/")
GATE = (".forgejo/scripts/release-gate.py", ".forgejo/scripts/release-gate-test.py")
ANCESTORS = 50  # how far back, in first-parent commits, a green base is looked for


def fetch(sha):
    url = "%s/api/v1/repos/%s/actions/runs?head_sha=%s&limit=50" % (
        os.environ["GITHUB_SERVER_URL"].rstrip("/"), os.environ["GITHUB_REPOSITORY"], sha)
    request = urllib.request.Request(url)
    if os.environ.get("GATE_TOKEN"):
        request.add_header("Authorization", "token " + os.environ["GATE_TOKEN"])
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.loads(response.read().decode(), strict=False)


def matching(sha, answer, workflow):
    return [r for r in answer.get("workflow_runs") or []
            if (r.get("commit_sha") or r.get("head_sha")) == sha and r.get("workflow_id") == workflow]


def states(sha, answer, workflow):
    """What the runs of workflow on sha ended with."""
    return [r.get("status") for r in matching(sha, answer, workflow)]


def receipt(sha, passed, answers):
    """Use the gate's responses, in query order. A later run must not change the recorded decision."""
    runs = {}
    if passed:
        base = next(commit for commit, answer in answers.items() if not missing(commit, answer))
        selected = dict.fromkeys(REQUIRED, base)
        if base != sha:
            selected[PUSH_BUILD] = sha
        for workflow, commit in selected.items():
            run = next(r for r in matching(commit, answers[commit], workflow) if r.get("status") == "success")
            runs[workflow] = {"commit": commit, "number": run.get("index_in_repo")}
    return {"input_commit": sha, "passed": passed, "runs": runs}


def missing(sha, answer):
    """The required workflows without a successful run on sha, each with what its runs on sha ended with."""
    result = {}
    for workflow, name in REQUIRED.items():
        ended = states(sha, answer, workflow)
        if "success" not in ended:
            result[name] = ended
    return result


def allowed(path):
    """Whether a release may carry a change to path past its green base."""
    if path in GATE or path.startswith(TOOLING):
        return True
    if "/src/" in "/" + path:
        return False  # documentation or Markdown inside a source tree may ship
    return path.endswith(".md") or path.startswith("docs/") or "/docs/" in path


def decide(sha, runs_of, ancestors, changed_between):
    """(passes, lines to print): both runs green on sha, or a green base and only build tooling changed since."""
    gaps = missing(sha, runs_of(sha))
    if not gaps:
        return True, ["%s green on %s" % (" and ".join(REQUIRED.values()), sha[:10])]
    lines = ["no successful %s run on %s (runs: %s)" % (name, sha[:10], ", ".join(ended) or "none")
             for name, ended in gaps.items()]
    base = next((a for a in ancestors if not missing(a, runs_of(a))), None)
    if base is None:
        return False, lines + ["no commit of the last %d has both runs green either." % ANCESTORS,
                               "Run them on main (Actions, run workflow) and release once both are green."]
    outside = [p for p in changed_between(base, sha) if not allowed(p)]
    if outside:
        return False, lines + ["%s has both runs green, but this commit changes since then what the build tooling "
                               "exception does not cover:" % base[:10]] + ["  " + p for p in outside] + [
                               "Run them on main (Actions, run workflow) and release once both are green."]
    push = states(sha, runs_of(sha), PUSH_BUILD)
    if "success" not in push:
        return False, lines + ["only build tooling changed since %s, but the push build (%s) of %s did not pass "
                               "(runs: %s)." % (base[:10], PUSH_BUILD, sha[:10], ", ".join(push) or "none")]
    return True, lines + ["only build tooling changed since %s: %s green there, and the push build green on %s"
                          % (base[:10], " and ".join(REQUIRED.values()), sha[:10])]


def git(*args):
    return subprocess.run(["git", *args], check=True, capture_output=True, text=True).stdout.splitlines()


def main(argv):
    sha = argv[1]
    if len(argv) > 2:
        with open(argv[2], encoding="utf-8") as file:
            saved = json.load(file, strict=False)
        lookup = lambda _: saved  # noqa: E731 - the saved answer holds the runs of every commit
    else:
        lookup = fetch
    answers = {}

    def runs_of(commit):
        if commit not in answers:
            answers[commit] = lookup(commit)
        return answers[commit]

    ancestors = git("rev-list", "--first-parent", "--max-count=%d" % (ANCESTORS + 1), sha)[1:]
    try:
        ok, lines = decide(sha, runs_of, ancestors, lambda base, head: git("diff", "--name-only", base, head))
    except (OSError, http.client.HTTPException, json.JSONDecodeError) as error:
        # A real release still stops. A dry run retains its checkout identity even if the forge was offline.
        ok, lines = False, [f"could not establish the release gate: {type(error).__name__}"]
    if os.environ.get("RELEASE_GATE_RECEIPT"):
        try:
            with open(os.environ["RELEASE_GATE_RECEIPT"], "w", encoding="utf-8") as file:
                json.dump(receipt(sha, ok, answers), file)
        except OSError:
            # Evidence is checked separately, not an additional pre-publication gate.
            print("::warning::could not write the release gate receipt")
    for line in lines:
        print(line)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
