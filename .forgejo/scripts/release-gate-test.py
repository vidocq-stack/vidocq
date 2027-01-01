#!/usr/bin/env python3
"""Tests of release-gate.py, offline: the runs of each commit are a dictionary, the history a list.

    python3 -I .forgejo/scripts/release-gate-test.py
"""
import importlib.util
import json
import os
import pathlib
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.dont_write_bytecode = True  # no __pycache__ next to the scripts

HERE = pathlib.Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("release_gate", HERE / "release-gate.py")
gate = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(gate)

RELEASED = "c" * 40
PARENT = "b" * 40
BASE = "a" * 40
CLI = "vidocq-runtime/vidocq-runtime-cli/src/main/java/io/vidocq/runtime/cli/update/VersionOrder.java"


def runs(sha, *workflows):
    """The answer of the runs API: one run of each (workflow, status) on sha."""
    return {"workflow_runs": [{"commit_sha": sha, "workflow_id": w, "status": s} for w, s in workflows]}


GREEN = (("nightly.yml", "success"), ("tck-nightly.yml", "success"))


def decide(answers, changed, ancestors=(PARENT, BASE)):
    return gate.decide(RELEASED, lambda sha: answers.get(sha, {"workflow_runs": []}), list(ancestors),
                       lambda base, sha: changed)


class ReleaseGateTest(unittest.TestCase):

    def test_lookup_outage_refuses_release_but_leaves_a_receipt_for_the_dry_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "gate.json"
            with patch.dict(os.environ, RELEASE_GATE_RECEIPT=str(path)), patch.object(gate, "git", return_value=[]), \
                    patch.object(gate, "fetch", side_effect=TimeoutError("no response")):
                self.assertEqual(1, gate.main(["release-gate.py", RELEASED]))
            self.assertEqual({"input_commit": RELEASED, "passed": False, "runs": {}}, json.loads(path.read_text()))

    def test_receipt_keeps_the_successful_runs_and_nothing_from_the_event_payload(self):
        result = runs(RELEASED, ("nightly.yml", "failure"), *GREEN)
        for index, run in enumerate(result["workflow_runs"], 101):
            run.update(index_in_repo=index, event_payload="not part of a receipt")
        self.assertEqual({
            "input_commit": RELEASED, "passed": True,
            "runs": {"nightly.yml": {"commit": RELEASED, "number": 102},
                     "tck-nightly.yml": {"commit": RELEASED, "number": 103}}},
            gate.receipt(RELEASED, True, {RELEASED: result}))

    def test_receipt_distinguishes_the_green_base_and_the_tooling_push(self):
        answers = {RELEASED: runs(RELEASED, ("ci.yml", "success")), PARENT: runs(PARENT),
                   BASE: runs(BASE, *GREEN)}
        for answer in answers.values():
            for index, run in enumerate(answer["workflow_runs"], 1):
                run["index_in_repo"] = index
        passed, _ = decide(answers, [CLI])
        actual = gate.receipt(RELEASED, passed, answers)
        self.assertEqual(BASE, actual["runs"]["nightly.yml"]["commit"])
        self.assertEqual(BASE, actual["runs"]["tck-nightly.yml"]["commit"])
        self.assertEqual(RELEASED, actual["runs"]["ci.yml"]["commit"])
        self.assertEqual({"input_commit": RELEASED, "passed": False, "runs": {}},
                         gate.receipt(RELEASED, False, answers))

    def test_green_runs_on_the_released_commit_pass(self):
        ok, lines = decide({RELEASED: runs(RELEASED, *GREEN)}, changed=["anything"])
        self.assertTrue(ok)
        self.assertIn("green on " + RELEASED[:10], lines[-1])

    def test_a_tooling_only_change_after_a_green_commit_passes_with_a_green_push_build(self):
        answers = {BASE: runs(BASE, *GREEN), RELEASED: runs(RELEASED, ("ci.yml", "success"))}
        ok, lines = decide(answers, changed=[CLI, "vidocq-runtime/docs/en/modules/ROOT/pages/cli.adoc"])
        self.assertTrue(ok)
        self.assertIn(BASE[:10], lines[-1])

    def test_a_change_outside_the_tooling_fails_and_names_the_file(self):
        core = "vidocq-runtime/vidocq-runtime-core/src/main/java/io/vidocq/runtime/core/Boot.java"
        answers = {BASE: runs(BASE, *GREEN), RELEASED: runs(RELEASED, ("ci.yml", "success"))}
        ok, lines = decide(answers, changed=[CLI, core])
        self.assertFalse(ok)
        self.assertTrue(any(core in line for line in lines))

    def test_the_push_build_of_the_released_commit_is_required(self):
        answers = {BASE: runs(BASE, *GREEN), RELEASED: runs(RELEASED, ("ci.yml", "cancelled"))}
        ok, lines = decide(answers, changed=[CLI])
        self.assertFalse(ok)
        self.assertTrue(any("ci.yml" in line or "push build" in line for line in lines))

    def test_the_nearest_ancestor_with_both_runs_green_is_the_base(self):
        answers = {PARENT: runs(PARENT, ("nightly.yml", "success")), BASE: runs(BASE, *GREEN),
                   RELEASED: runs(RELEASED, ("ci.yml", "success"))}
        ok, lines = decide(answers, changed=[CLI])
        self.assertTrue(ok)
        self.assertIn(BASE[:10], lines[-1])

    def test_no_green_ancestor_fails(self):
        ok, _ = decide({RELEASED: runs(RELEASED, ("ci.yml", "success"))}, changed=[CLI])
        self.assertFalse(ok)

    def test_the_paths_a_release_may_carry_past_its_green_base(self):
        for path in (CLI,
                     "vidocq-runtime/vidocq-runtime-tooling/src/main/java/x/Y.java",
                     "vidocq-runtime/vidocq-runtime-maven-plugin/src/it/a/pom.xml",
                     "vidocq-runtime/docs/en/modules/ROOT/pages/upgrading-from-0.5.0.adoc",
                     "vidocq-components/vidocq-components-transport/chappe/docs/en/modules/ROOT/nav.adoc",
                     "vidocq-runtime/BUG.md",
                     ".forgejo/scripts/release-gate.py",
                     ".forgejo/scripts/release-gate-test.py"):
            self.assertTrue(gate.allowed(path), path)
        for path in ("vidocq-runtime/vidocq-runtime-core/src/main/java/x/Y.java",
                     "pom.xml",
                     ".forgejo/workflows/release.yml",
                     ".forgejo/scripts/release.sh",
                     "vidocq-runtime/vidocq-runtime-cli-extra/src/X.java"):
            self.assertFalse(gate.allowed(path), path)


if __name__ == "__main__":
    unittest.main()
