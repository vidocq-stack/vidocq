#!/usr/bin/env python3
"""Tests of check-bug-ids.py, on a throwaway git repository.

Run: python3 -I -B .forgejo/scripts/check-bug-ids-test.py
"""
import subprocess
import sys
import tempfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "check-bug-ids.py"


def git(repo, *args):
    return subprocess.run(["git", "-C", str(repo), *args], capture_output=True, text=True, check=True).stdout.strip()


def entry(bug):
    return f"## {bug} — something\n\n- **Date**: 2026-12-05\n\n"


def case(base_files, head_files, tip_files=None):
    """-> (exit status, output) of the script between a commit holding base_files and one holding head_files, and a
    tip holding tip_files on a branch of its own from the base."""
    with tempfile.TemporaryDirectory() as tmp:
        repo = Path(tmp)
        git(repo, "init", "-q", "-b", "main")
        for key, value in (("user.name", "t"), ("user.email", "t@t"), ("commit.gpgsign", "false")):
            git(repo, "config", key, value)
        for files in (base_files, head_files):
            for old in repo.rglob("BUG.md"):
                old.unlink()
            for name, bugs in files.items():
                path = repo / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("# BUG\n\n" + "".join(entry(b) for b in bugs), encoding="utf-8")
            git(repo, "add", "-A")
            git(repo, "commit", "-q", "--allow-empty", "-m", "c")
        args = ["HEAD~1", "HEAD"]
        if tip_files is not None:
            git(repo, "checkout", "-q", "-b", "tip", "HEAD~1")
            for old in repo.rglob("BUG.md"):
                old.unlink()
            for name, bugs in tip_files.items():
                path = repo / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("# BUG\n\n" + "".join(entry(b) for b in bugs), encoding="utf-8")
            git(repo, "add", "-A")
            git(repo, "commit", "-q", "--allow-empty", "-m", "tip")
            git(repo, "checkout", "-q", "main")
            args = ["HEAD~1", "HEAD", "tip"]
        out = subprocess.run([sys.executable, "-I", "-B", str(SCRIPT), *args], cwd=repo,
                             capture_output=True, text=True)
        return out.returncode, out.stdout


failures = 0


def expect(name, status, fragment, result):
    global failures
    if result[0] == status and fragment in result[1]:
        print(f"ok   {name}")
    else:
        print(f"FAIL {name}: expected {status} with '{fragment}', got {result}")
        failures += 1


A, B, C = "BUG-20261205-01", "BUG-20261205-02", "BUG-20261205-03"
expect("a new id: fine", 0, "0 added",
       case({"x/BUG.md": [A]}, {"x/BUG.md": [A], "y/BUG.md": [B]}))
expect("a new entry under an id another file holds: refused, naming both files", 1, "x/BUG.md, y/BUG.md",
       case({"x/BUG.md": [A]}, {"x/BUG.md": [A], "y/BUG.md": [A]}))
expect("the same new id twice in one pull request: refused", 1, B,
       case({"x/BUG.md": [A]}, {"x/BUG.md": [A, B], "y/BUG.md": [B]}))
expect("an id already duplicated at the base: not this pull request's doing", 0, "0 added",
       case({"x/BUG.md": [A], "y/BUG.md": [A]}, {"x/BUG.md": [A, C], "y/BUG.md": [A]}))
expect("a third entry under an id already duplicated: refused", 1, A,
       case({"x/BUG.md": [A], "y/BUG.md": [A]}, {"x/BUG.md": [A], "y/BUG.md": [A], "z/BUG.md": [A]}))
expect("an entry renumbered away from a duplicate: fine", 0, "0 added",
       case({"x/BUG.md": [A], "y/BUG.md": [A]}, {"x/BUG.md": [A], "y/BUG.md": [C]}))
expect("an id another pull request merged into the target since the base: refused", 1, "x/BUG.md, z/BUG.md",
       case({"x/BUG.md": [A]}, {"x/BUG.md": [A, B]}, {"x/BUG.md": [A], "z/BUG.md": [B]}))
expect("the target moved with other ids: fine", 0, "0 added",
       case({"x/BUG.md": [A]}, {"x/BUG.md": [A, B]}, {"x/BUG.md": [A], "z/BUG.md": [C]}))

print()
if failures:
    print(f"{failures} test(s) failed")
    sys.exit(1)
print("all tests passed")
