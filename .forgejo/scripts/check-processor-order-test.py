#!/usr/bin/env python3
"""Tests of check-processor-order.py, on small effective poms.

Run: python3 -I -B .forgejo/scripts/check-processor-order-test.py
"""
import os
import subprocess
import sys
import tempfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "check-processor-order.py"


def project(artifact, parent=None, deps=(), processors=(), plugin_deps=()):
    parent_xml = f"<parent><artifactId>{parent}</artifactId></parent>" if parent else ""
    deps_xml = "".join(f"<dependency><artifactId>{d}</artifactId></dependency>" for d in deps)
    paths = "".join(f"<path><artifactId>{p}</artifactId></path>" for p in processors)
    pdeps = "".join(f"<dependency><artifactId>{d}</artifactId></dependency>" for d in plugin_deps)
    return (f'<project xmlns="http://maven.apache.org/POM/4.0.0">{parent_xml}<artifactId>{artifact}</artifactId>'
            f"<dependencies>{deps_xml}</dependencies><build><plugins><plugin>"
            f"<artifactId>maven-compiler-plugin</artifactId><configuration><annotationProcessorPaths>{paths}"
            f"</annotationProcessorPaths></configuration><dependencies>{pdeps}</dependencies></plugin></plugins>"
            f"</build></project>")


def run(*projects):
    """-> (exit status, output) of the script on an effective pom holding the projects."""
    with tempfile.NamedTemporaryFile("w", suffix=".xml", delete=False, encoding="utf-8") as f:
        f.write("<projects>" + "".join(projects) + "</projects>")
    try:
        out = subprocess.run([sys.executable, "-I", "-B", str(SCRIPT), f.name], capture_output=True, text=True)
        return out.returncode, out.stdout
    finally:
        os.unlink(f.name)


failures = 0


def expect(name, status, fragment, result):
    global failures
    if result[0] == status and fragment in result[1]:
        print(f"ok   {name}")
    else:
        print(f"FAIL {name}: expected {status} with '{fragment}', got {result}")
        failures += 1


expect("a processor of the reactor on the path only: reported", 1, "app compiles with proc",
       run(project("proc"), project("app", processors=["proc"])))
expect("the same processor as a plugin dependency: fine", 0, "0 compiling",
       run(project("proc"), project("app", processors=["proc"], plugin_deps=["proc"])))
expect("a processor already upstream through a dependency: fine", 0, "0 compiling",
       run(project("proc"), project("lib", deps=["proc"]), project("app", deps=["lib"], processors=["proc"])))
expect("a processor upstream through the parent: fine", 0, "0 compiling",
       run(project("proc"), project("parent", plugin_deps=["proc"]), project("app", parent="parent",
                                                                             processors=["proc"])))
expect("a processor outside the reactor: not this check's business", 0, "0 compiling",
       run(project("app", processors=["lombok"])))
expect("a module naming itself: ignored", 0, "0 compiling",
       run(project("proc", processors=["proc"])))
expect("an unreadable file: exit 2", 2, "", (subprocess.run([sys.executable, "-I", "-B", str(SCRIPT), "/nonexistent"],
                                                          capture_output=True, text=True).returncode, ""))

print()
if failures:
    print(f"{failures} test(s) failed")
    sys.exit(1)
print("all tests passed")
