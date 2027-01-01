#!/usr/bin/env python3
"""Tests of check-unpublished-dependencies.py, on small reactors written in a temporary folder.

Run: python3 -I -B .forgejo/scripts/check-unpublished-dependencies-test.py
"""
import subprocess
import sys
import tempfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "check-unpublished-dependencies.py"
NS = "http://maven.apache.org/POM/4.0.0"


def pom(artifact, modules=(), deps=(), skip=None, deploys_snapshot=False):
    props = f"<properties><maven.deploy.skip>{skip}</maven.deploy.skip></properties>" if skip is not None else ""
    mods = "".join(f"<module>{m}</module>" for m in modules)
    deps_xml = "".join(f"<dependency><groupId>g</groupId><artifactId>{d}</artifactId><scope>{s}</scope></dependency>"
                       for d, s in deps)
    deploy = ("<build><plugins><plugin><artifactId>maven-deploy-plugin</artifactId>"
              "<configuration><skip>false</skip></configuration></plugin></plugins></build>") if deploys_snapshot else ""
    return (f'<project xmlns="{NS}"><groupId>g</groupId><artifactId>{artifact}</artifactId>{props}'
            f"<modules>{mods}</modules><dependencies>{deps_xml}</dependencies>{deploy}</project>")


def run(*projects):
    """projects: pom() of the modules under the root -> (exit status, output) of the script on that reactor."""
    with tempfile.TemporaryDirectory() as root:
        names = []
        for text in projects:
            name = text.split("<artifactId>", 1)[1].split("<", 1)[0]
            names.append(name)
            (Path(root) / name).mkdir()
            (Path(root) / name / "pom.xml").write_text(text, encoding="utf-8")
        (Path(root) / "pom.xml").write_text(pom("root", modules=names), encoding="utf-8")
        out = subprocess.run([sys.executable, "-I", "-B", str(SCRIPT)], cwd=root, capture_output=True, text=True)
        return out.returncode, out.stdout


failures = 0


def expect(name, status, fragment, result):
    global failures
    if result[0] == status and fragment in result[1]:
        print(f"ok   {name}")
    else:
        print(f"FAIL {name}: expected {status} with '{fragment}', got {result}")
        failures += 1


expect("a published project on published projects only: fine", 0, "every module",
       run(pom("lib"), pom("app", deps=[("lib", "compile")])))
expect("a dependency whose SNAPSHOT is never deployed: reported", 1, "never deploys its SNAPSHOT",
       run(pom("fixtures", skip="true"), pom("tests", skip="true", deps=[("fixtures", "test")])))
expect("a dependency that deploys its SNAPSHOT, between unpublished projects: fine", 0, "every module",
       run(pom("fixtures", skip="true", deploys_snapshot=True),
           pom("tests", skip="true", deps=[("fixtures", "test")])))
expect("a published project with a test dependency on a project the release leaves out: reported", 1,
       "grpc depends on fixtures, which release.sh leaves out of a release",
       run(pom("fixtures", skip="true", deploys_snapshot=True), pom("grpc", deps=[("fixtures", "test")])))

print(f"{failures} failure(s)")
sys.exit(1 if failures else 0)
