#!/usr/bin/env python3
"""Tests of tck_projects.py: the TCK runner projects a component's root pom declares.

Run: python3 -I -B .forgejo/scripts/tck-projects-test.py
"""
import importlib.util
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("tck_projects", HERE / "tck_projects.py")
tck_projects = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tck_projects)

failures = 0


def check(name, expected, actual):
    global failures
    if expected == actual:
        print("ok   " + name)
    else:
        print(f"FAIL {name}: expected {expected!r}, got {actual!r}")
        failures += 1


def pom(directory, properties):
    path = Path(directory) / "pom.xml"
    path.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
                    f"<properties>{properties}</properties></project>\n")
    return str(path)


with tempfile.TemporaryDirectory() as tmp:
    projects, warning = tck_projects.read(pom(tmp, "<ci.tck.projects> a/r1,\n  a/r2 ,</ci.tck.projects>"))
    check("the new name ci.tck.projects", ["a/r1", "a/r2"], projects)
    check("the new name alone warns nothing", None, warning)

    projects, warning = tck_projects.read(pom(tmp, "<ci.tck.modules>a/r1,a/r2</ci.tck.modules>"))
    check("the old name ci.tck.modules is still read", ["a/r1", "a/r2"], projects)
    check("... with a warning naming the new one", True,
          warning is not None and "ci.tck.modules" in warning and "ci.tck.projects" in warning)

    projects, warning = tck_projects.read(pom(tmp, "<ci.tck.modules>old/r</ci.tck.modules>"
                                                   "<ci.tck.projects>new/r</ci.tck.projects>"))
    check("both set, the new name wins", ["new/r"], projects)
    check("... and the old one is reported as ignored", True,
          warning is not None and "ci.tck.modules" in warning and "ignored" in warning)

    check("neither set, nothing", ([], None), tck_projects.read(pom(tmp, "<ci.tck.command>x</ci.tck.command>")))

    path = Path(tmp) / "pom.xml"
    path.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion></project>')
    check("no properties at all, nothing", ([], None), tck_projects.read(str(path)))

workflow = (HERE.parent / "workflows" / "tck-nightly.yml").read_text()
check("tck-nightly.yml reads the runners through tck_projects.py", True, "tck_projects.read(" in workflow)

if failures:
    print(f"{failures} test(s) failed")
    sys.exit(1)
print("all tests passed")
