"""Tests of install-tck.sh. Run: python3 -m unittest discover -s tools -v (from noether-jpa-tck).

The script is copied into a scratch Noether folder, next to a fake mvnw that logs its arguments and puts the file it
is given where Maven would; the bundle is a fake one, served from a file:// URL. Every artifact goes into the local
repository the run script reads (.tck-repository in the Noether folder, or TCK_LOCAL_REPOSITORY), with the shared
~/.m2/repository as a read-only tail, never into ~/.m2 itself (BUG-20261123-57). Nothing is downloaded or built.
Scratch files live under ../target/tool-tests, never in the system temporary directory.
"""
import hashlib
import os
import pathlib
import shutil
import subprocess
import unittest
import zipfile

RUNNER = pathlib.Path(__file__).resolve().parent.parent
SCRATCH = RUNNER / "target" / "tool-tests" / "install-tck"
VERSION = "3.2.1"
JARS = ["persistence-tck-common", "persistence-tck-spec-tests", "dbprocedures"]
END = "--invocation-end--"

FAKE_MAVEN = """#!/usr/bin/env python3
import os, pathlib, shutil, sys
args = sys.argv[1:]
with open(os.environ["MAVEN_ARGS_LOG"], "a") as log:
    log.write("".join("<%s>\\n" % a for a in args) + "--invocation-end--\\n")
values = dict(a[2:].split("=", 1) for a in args if a.startswith("-D") and "=" in a)
source = pathlib.Path(values["file"])
artifact, version = source.name.split("-%s" % "3.2.1")[0], "3.2.1"
target = pathlib.Path(values["maven.repo.local"]) / "jakarta" / "tck" / artifact / version / source.name
target.parent.mkdir(parents=True, exist_ok=True)
shutil.copy(source, target)
"""


class InstallTckTest(unittest.TestCase):
    def setUp(self):
        shutil.rmtree(SCRATCH, ignore_errors=True)
        self.noether = SCRATCH / "noether"
        self.runner = self.noether / "noether-persistence" / "noether-jpa-tck"
        self.runner.mkdir(parents=True)
        shutil.copy(RUNNER / "install-tck.sh", self.runner / "install-tck.sh")
        mvnw = self.noether / "mvnw"
        mvnw.write_text(FAKE_MAVEN)
        mvnw.chmod(0o755)
        self.home = SCRATCH / "home"
        self.home.mkdir()
        self.log = SCRATCH / "maven-args.log"
        self.zip = SCRATCH / "tck.zip"
        with zipfile.ZipFile(self.zip, "w") as z:
            a = "persistence-tck/artifacts/"
            z.writestr(a + "persistence-tck-%s.pom" % VERSION, "pom")
            for jar in JARS:
                for suffix in (".jar", ".pom", "-sources.jar"):
                    z.writestr(a + jar + "-" + VERSION + suffix, jar)
            z.writestr("persistence-tck/sql/postgresql/postgresql.ddl.persistence.sql", "-- ddl")

    def install(self, **environment):
        env = dict(os.environ, HOME=str(self.home), MAVEN_ARGS_LOG=str(self.log), TCK_URL=self.zip.as_uri(),
                   TCK_SHA256=hashlib.sha256(self.zip.read_bytes()).hexdigest())
        env.pop("TCK_LOCAL_REPOSITORY", None)
        env.update(environment)
        result = subprocess.run(["/bin/bash", str(self.runner / "install-tck.sh")], cwd=SCRATCH, env=env,
                                capture_output=True, text=True)
        log = self.log.read_text().splitlines() if self.log.exists() else []
        return result, log

    def test_the_tck_is_installed_into_the_repository_of_the_noether_folder(self):
        result, log = self.install()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(4, log.count(END), log)
        self.assertEqual(4, log.count("<-Dmaven.repo.local=%s>" % (self.noether / ".tck-repository")), log)
        self.assertEqual(4, log.count("<-Dmaven.repo.local.tail=%s>" % (self.home / ".m2" / "repository")), log)

    def test_the_environment_moves_the_repository(self):
        elsewhere = SCRATCH / "elsewhere"

        result, log = self.install(TCK_LOCAL_REPOSITORY=str(elsewhere))

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(4, log.count("<-Dmaven.repo.local=%s>" % elsewhere), log)

    def test_a_tck_already_in_the_shared_repository_is_not_installed_again(self):
        self.install(TCK_LOCAL_REPOSITORY=str(self.home / ".m2" / "repository"))
        self.log.unlink()

        result, log = self.install()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual([], log)

    def test_a_bundle_with_another_sha256_is_refused(self):
        result, log = self.install(TCK_SHA256="0" * 64)

        self.assertNotEqual(0, result.returncode)
        self.assertIn("SHA-256 mismatch", result.stderr)
        self.assertEqual([], log)


if __name__ == "__main__":
    unittest.main()
