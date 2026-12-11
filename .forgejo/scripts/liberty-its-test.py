#!/usr/bin/env python3
"""Tests of liberty-its.py, on a throwaway reactor layout.

Run: python3 -I -B .forgejo/scripts/liberty-its-test.py
"""
import subprocess
import sys
import tempfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "liberty-its.py"

LAYOUT = [
    "pom.xml",
    "vidocq-parent/pom.xml",
    "comps/knock/pom.xml",
    "comps/knock/knock-core/pom.xml",
    "comps/knock/knock-it-other-containers/pom.xml",
    "comps/knock/knock-it-other-containers/knock-it-openliberty/pom.xml",
    "comps/ravel/pom.xml",
    "comps/ravel/ravel-it-other-containers/ravel-it-openliberty/pom.xml",
    # a test fixture, not a module of the reactor
    "comps/ravel/ravel-core/src/test/resources/fake-it-openliberty/pom.xml",
]
KNOCK = "comps/knock/knock-it-other-containers/knock-it-openliberty"
RAVEL = "comps/ravel/ravel-it-other-containers/ravel-it-openliberty"


def run(changed):
    """-> the modules the script leaves out for that list of changed files."""
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        for name in LAYOUT:
            (root / name).parent.mkdir(parents=True, exist_ok=True)
            (root / name).write_text("<project/>", encoding="utf-8")
        out = subprocess.run([sys.executable, "-I", "-B", str(SCRIPT), str(root)], input="\n".join(changed),
                             capture_output=True, text=True, check=True).stdout.strip()
        assert out.startswith("exclude="), out
        value = out[len("exclude="):]
        return sorted(v[1:] for v in value.split(",")) if value else []


CASES = [
    ("a change elsewhere leaves them all out", ["comps/other/Foo.java"], [KNOCK, RAVEL]),
    ("a source change of the brick leaves its test out", ["comps/knock/knock-core/src/main/java/A.java"],
     [KNOCK, RAVEL]),
    ("a pom of the brick runs its test", ["comps/knock/knock-core/pom.xml"], [RAVEL]),
    ("the component pom runs its test", ["comps/ravel/pom.xml"], [KNOCK]),
    ("a file of the test module runs it", [KNOCK + "/src/test/java/T.java"], [RAVEL]),
    ("vidocq-parent runs them all", ["vidocq-parent/pom.xml"], []),
    ("the root pom runs them all", ["pom.xml"], []),
    ("no change leaves them all out", [], [KNOCK, RAVEL]),
]


def main():
    failures = 0
    for name, changed, expected in CASES:
        got = run(changed)
        status = "ok" if got == expected else "FAIL"
        failures += status == "FAIL"
        print(f"{status}  {name}" + ("" if got == expected else f": expected {expected}, got {got}"))
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
