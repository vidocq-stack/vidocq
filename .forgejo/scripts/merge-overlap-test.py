#!/usr/bin/env python3
"""Tests of merge-overlap.py, on a small reactor in a throwaway git repository.

The reactor: the root pom, parent of core and of the grouping pom web; web is the parent of web-api and web-impl;
web-impl depends on core. Each case commits the pull request's side and main's side on two branches from one base.
Run: python3 -I -B .forgejo/scripts/merge-overlap-test.py
"""
import os
import subprocess
import sys
import tempfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "merge-overlap.py"


def pom(artifact, parent=None, deps=()):
    parent_xml = f"<parent><groupId>g</groupId><artifactId>{parent}</artifactId></parent>" if parent else ""
    deps_xml = "".join(f"<dependency><artifactId>{d}</artifactId></dependency>" for d in deps)
    return (f'<project xmlns="http://maven.apache.org/POM/4.0.0">{parent_xml}<artifactId>{artifact}</artifactId>'
            f"<dependencies>{deps_xml}</dependencies></project>\n")


LAYOUT = {
    "pom.xml": pom("root"),
    "core/pom.xml": pom("core", "root"),
    "core/src/main/java/C.java": "class C {}\n",
    "web/pom.xml": pom("web", "root"),
    "web/web-api/pom.xml": pom("web-api", "web"),
    "web/web-api/src/main/java/A.java": "class A {}\n",
    "web/web-impl/pom.xml": pom("web-impl", "web", ["core", "web-api"]),
    "web/web-impl/src/main/java/I.java": "class I {}\n",
    "web/web-impl/src/it/fixture/pom.xml": pom("fixture", "web-impl"),
    "tools/run.sh": "echo run\n",
}


def git(repo, *args):
    return subprocess.run(["git", "-C", str(repo), *args], capture_output=True, text=True, check=True).stdout.strip()


def write(repo, files):
    for name, content in files.items():
        path = repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")


def change(repo, files, who):
    """Appends a line to each file (a comment to a pom.xml, which stays a pom), or creates it."""
    for name in files:
        path = repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        old = path.read_text(encoding="utf-8") if path.exists() else ""
        path.write_text(old + (f"<!-- {who} -->\n" if name.endswith("pom.xml") else f"{who}\n"), encoding="utf-8")


def case(pr_files, main_files):
    """-> (exit status, output) of the script for a pull request and main changing those files from one base."""
    with tempfile.TemporaryDirectory() as tmp:
        repo = Path(tmp)
        git(repo, "init", "-q", "-b", "main")
        for key, value in (("user.name", "t"), ("user.email", "t@t"), ("commit.gpgsign", "false")):
            git(repo, "config", key, value)
        write(repo, LAYOUT)
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", "base")
        base = git(repo, "rev-parse", "HEAD")
        git(repo, "checkout", "-q", "-b", "pr")
        change(repo, pr_files, "pull request")
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "--allow-empty", "-m", "pr")
        head = git(repo, "rev-parse", "HEAD")
        git(repo, "checkout", "-q", "main")
        change(repo, main_files, "main")
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "--allow-empty", "-m", "main")
        out = subprocess.run([sys.executable, str(SCRIPT), base, "main", head], cwd=repo, capture_output=True,
                             text=True, env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"})
        return out.returncode, out.stdout.strip()


failures = 0


def check(name, expected_status, expected_text, result):
    global failures
    status, text = result
    if status == expected_status and expected_text in text:
        print(f"ok   {name}")
    else:
        print(f"FAIL {name}: expected {expected_status} with '{expected_text}', got {status}: {text}")
        failures += 1


check("two modules with nothing in common: independent", 0, "none in common",
      case(["web/web-api/src/main/java/A.java"], ["core/src/main/java/C.java"]))
check("the same module: validated again, naming it", 1, "both changed 1 module(s): core",
      case(["core/src/main/java/C.java"], ["core/src/main/java/D.java"]))
check("one side depends on the other's module: not counted (main's build sees it)", 0, "none in common",
      case(["web/web-impl/src/main/java/I.java"], ["core/src/main/java/C.java"]))
check("the root pom on main: a change of every module", 1, "core",
      case(["core/src/main/java/C.java"], ["pom.xml"]))
check("a grouping pom: a change of the modules inheriting from it, down the chain", 1, "web/web-impl",
      case(["web/pom.xml"], ["web/web-impl/src/main/java/I.java"]))
check("a grouping pom does not reach a module outside it", 0, "none in common",
      case(["web/pom.xml"], ["core/src/main/java/C.java"]))
check("documentation on main only: independent", 0, "documentation only",
      case(["core/src/main/java/C.java"], ["core/README.md", "web/docs/guide.txt"]))
check("documentation in the pull request only: independent", 0, "documentation only",
      case(["core/notes.adoc"], ["core/src/main/java/C.java"]))
check(".forgejo/ counts for neither side", 0, "documentation only",
      case(["core/src/main/java/C.java"], [".forgejo/workflows/pr.yml"]))
check("files outside every module belong to the root", 1, ".",
      case(["tools/run.sh"], ["tools/other.sh"]))
check("a pom.xml under src/ is not a module: its file belongs to the module above", 1, "web/web-impl",
      case(["web/web-impl/src/it/fixture/pom.xml"], ["web/web-impl/src/main/java/I.java"]))
check("a source file of a parent module is not its pom.xml: only that module", 0, "none in common",
      case(["web/build.txt"], ["web/web-api/src/main/java/A.java"]))

print()
if failures:
    print(f"{failures} test(s) failed")
    sys.exit(1)
print("all tests passed")
