#!/usr/bin/env python3
"""Tests of nightly-status.py, offline: SonarQube and the forge are dictionaries of answers.

    python3 -I .forgejo/scripts/nightly-status-test.py
"""
import contextlib
import importlib.util
import io
import json
import os
import pathlib
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True  # no __pycache__ next to the scripts

HERE = pathlib.Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("nightly_status", HERE / "nightly-status.py")
status = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(status)

REPORT_TASK = """projectKey=the-vidocq-project
serverUrl=https://sonar.example
dashboardUrl=https://sonar.example/dashboard?id=the-vidocq-project&branch=main
ceTaskId=AZ-task
ceTaskUrl=https://sonar.example/api/ce/task?id=AZ-task
"""

RED_GATE = {"projectStatus": {"status": "ERROR", "conditions": [
    {"metricKey": "new_coverage", "status": "ERROR", "actualValue": "71.2", "errorThreshold": "80"},
    {"metricKey": "new_duplicated_lines_density", "status": "OK", "actualValue": "0.4"}]}}


def sonar_of(answers):
    """A sonar(path) that answers from a dictionary of path prefixes."""
    def sonar(path):
        for prefix, answer in answers.items():
            if path.startswith(prefix):
                if isinstance(answer, Exception):
                    raise answer
                return answer
        raise AssertionError("unexpected SonarQube request " + path)
    return sonar


class SonarGateTest(unittest.TestCase):

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.report = pathlib.Path(self.dir.name, "report-task.txt")

    def tearDown(self):
        self.dir.cleanup()

    def gate(self, answers):
        return status.sonar_gate(str(self.report), sonar_of(answers))

    def test_a_green_gate_is_a_success(self):
        self.report.write_text(REPORT_TASK)
        verdict = self.gate({"/api/ce/task": {"task": {"status": "SUCCESS", "analysisId": "A1"}},
                             "/api/qualitygates/project_status": {"projectStatus": {"status": "OK"}}})
        self.assertEqual("success", verdict.state)
        self.assertFalse(verdict.red)
        self.assertIn("dashboard?id=the-vidocq-project", verdict.url)

    def test_a_red_gate_is_a_failure_that_names_its_failed_conditions_only(self):
        self.report.write_text(REPORT_TASK)
        verdict = self.gate({"/api/ce/task": {"task": {"status": "SUCCESS", "analysisId": "A1"}},
                             "/api/qualitygates/project_status?analysisId=A1": RED_GATE})
        self.assertEqual("failure", verdict.state)
        self.assertTrue(verdict.red)
        self.assertIn("new_coverage 71.2", verdict.summary)
        self.assertNotIn("duplicated", verdict.summary)

    def test_no_report_task_means_no_analysis(self):
        verdict = self.gate({})
        self.assertEqual("warning", verdict.state)
        self.assertTrue(verdict.red)
        self.assertIn("no analysis", verdict.summary)

    def test_an_analysis_the_server_did_not_process_is_not_a_verdict(self):
        self.report.write_text(REPORT_TASK)
        verdict = self.gate({"/api/ce/task": {"task": {"status": "FAILED"}}})
        self.assertEqual("warning", verdict.state)
        self.assertTrue(verdict.red)
        self.assertIn("FAILED", verdict.summary)

    def test_a_server_that_does_not_answer_is_not_a_verdict(self):
        self.report.write_text(REPORT_TASK)
        verdict = self.gate({"/api/ce/task": OSError("connection refused")})
        self.assertEqual("warning", verdict.state)
        self.assertTrue(verdict.red)


class PostTest(unittest.TestCase):

    def test_the_status_goes_to_the_commit_of_the_run_with_a_link_to_the_run(self):
        sent = []
        env = {"GITHUB_SERVER_URL": "https://forge.example/", "GITHUB_REPOSITORY": "Vidocq/vidocq",
               "GITHUB_SHA": "c" * 40, "GITHUB_RUN_NUMBER": "12434", "STATUS_TOKEN": "t0ken"}
        status.post("nightly / tests", "success", "x" * 300, env=env, send=lambda request: sent.append(request))
        request = sent[0]
        self.assertEqual("https://forge.example/api/v1/repos/Vidocq/vidocq/statuses/" + "c" * 40, request.full_url)
        self.assertEqual("token t0ken", request.get_header("Authorization"))
        body = json.loads(request.data)
        self.assertEqual({"context": "nightly / tests", "state": "success"},
                         {k: body[k] for k in ("context", "state")})
        self.assertEqual("https://forge.example/Vidocq/vidocq/actions/runs/12434", body["target_url"])
        self.assertLessEqual(len(body["description"]), status.DESCRIPTION_MAX)

    def test_a_post_that_fails_is_a_warning_never_an_error(self):
        def refuse(_):
            raise OSError("HTTP 403")
        env = {"GITHUB_SERVER_URL": "https://forge.example", "GITHUB_REPOSITORY": "Vidocq/vidocq",
               "GITHUB_SHA": "c" * 40, "GITHUB_RUN_NUMBER": "1", "STATUS_TOKEN": "t"}
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertFalse(status.post("nightly / tests", "failure", "red", env=env, send=refuse))
        self.assertIn("::warning", out.getvalue())


class MainTest(unittest.TestCase):

    def test_tests_maps_the_outcome_of_the_build_step(self):
        posted = []
        original = status.post
        status.post = lambda context, state, description, **_: posted.append((context, state)) or True
        try:
            for outcome, state in (("success", "success"), ("failure", "failure")):
                self.assertEqual(0, status.main(["nightly-status.py", "tests", outcome]))
                self.assertEqual(("nightly / tests", state), posted[-1])
            self.assertEqual(0, status.main(["nightly-status.py", "tests", "cancelled"]))
            self.assertEqual(2, len(posted))  # a cancelled build records no verdict
        finally:
            status.post = original

    def test_sonar_writes_the_outputs_the_alert_step_reads(self):
        with tempfile.TemporaryDirectory() as work:
            output = pathlib.Path(work, "output")
            output.write_text("")
            original_post, original_sonar = status.post, status.sonar_client
            status.post = lambda *_, **__: True
            status.sonar_client = lambda: sonar_of({})
            old = os.environ.get("GITHUB_OUTPUT")
            os.environ["GITHUB_OUTPUT"] = str(output)
            try:
                with contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(0, status.main(["nightly-status.py", "sonar", str(pathlib.Path(work, "none"))]))
            finally:
                status.post, status.sonar_client = original_post, original_sonar
                if old is None:
                    del os.environ["GITHUB_OUTPUT"]
                else:
                    os.environ["GITHUB_OUTPUT"] = old
            lines = output.read_text().splitlines()
            self.assertIn("red=true", lines)
            self.assertTrue(any(line.startswith("summary=") for line in lines))


if __name__ == "__main__":
    unittest.main()
