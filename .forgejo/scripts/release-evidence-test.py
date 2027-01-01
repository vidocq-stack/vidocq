#!/usr/bin/env python3
"""Offline checks of the RC1 evidence, with a small release reactor and two in-memory registries."""
from contextlib import ExitStack, redirect_stderr, redirect_stdout
import hashlib
import http.client
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

HERE = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("evidence", HERE / "release-evidence.py")
evidence = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(evidence)

VERSION = "1.0.0-RC1"
INPUT = "a" * 40
RELEASE = "b" * 40
ROOT = ("io.vidocq", "vidocq-build")
BOM = ("io.vidocq.runtime", "vidocq-runtime-bom")
CRAC = ("io.vidocq.runtime.extensions.essentials", "vidocq-runtime-crac-extension")
CLI = ("io.vidocq.runtime", "vidocq-runtime-cli")
TESTS = ("io.vidocq", "tests")
CI_ONLY = ("io.vidocq.runtime", "it-app")


def coordinates(ga, version=VERSION):
    return f"<groupId>{ga[0]}</groupId><artifactId>{ga[1]}</artifactId><version>{version}</version>"


def pom(ga, body="", kind="jar"):
    return (f'<project xmlns="http://maven.apache.org/POM/4.0.0">{coordinates(ga)}'
            f'<packaging>{kind}</packaging>{body}</project>').encode()


def path(ga, suffix):
    group, name = ga
    return f"{group.replace('.', '/')}/{name}/{VERSION}/{name}-{VERSION}{suffix}"


def archive(name, data):
    archive = io.BytesIO()
    with zipfile.ZipFile(archive, "w") as out:
        out.writestr(name, data)
    return archive.getvalue()


def jar(ga, commit=RELEASE):
    return archive(f"META-INF/vidocq/build-info/{ga[1]}.properties",
                   f"git.build.version={VERSION}\ngit.commit.id.abbrev={commit[:8]}\n")


def distribution(cli):
    return archive(f"modules/{CLI[1]}-{VERSION}.jar", cli)


def reactor():
    members = "".join(f"<dependency>{coordinates(ga)}</dependency>" for ga in (CLI, CRAC))
    root = """<modules><module>bom</module><module>cli</module><module>tests</module></modules>
        <profiles>
          <profile><id>crac</id><modules><module>crac</module></modules></profile>
          <profile><id>incubator</id><modules><module>vidocq-incubator</module></modules></profile>
        </profiles>"""
    # Like vidocq-runtime-integration-tests: a profile that Forgejo's CI=true turns on, and one that no release uses.
    tests = """<properties><maven.deploy.skip>true</maven.deploy.skip></properties>
        <profiles>
          <profile><id>it</id><activation><property><name>env.CI</name></property></activation>
            <modules><module>ci</module></modules></profile>
          <profile><id>tck</id><modules><module>tck</module></modules></profile>
        </profiles>"""
    return {
        ".forgejo/release-patch.json": b'{"profiles":["release","crac","repackaged-api"]}',
        "pom.xml": pom(ROOT, root, "pom"),
        "bom/pom.xml": pom(BOM, f"<dependencyManagement><dependencies>{members}</dependencies></dependencyManagement>", "pom"),
        "cli/pom.xml": pom(CLI),
        "crac/pom.xml": pom(CRAC),
        "tests/pom.xml": pom(TESTS, tests, "pom"),
        "tests/ci/pom.xml": pom(CI_ONLY, f"<parent><groupId>{TESTS[0]}</groupId><artifactId>{TESTS[1]}</artifactId></parent>"),
        "vidocq-incubator/pom.xml": pom(("io.vidocq", "experiment")),
    }


def files():
    poms = reactor()
    sbom = {"bomFormat": "CycloneDX",
            "metadata": {"component": {"group": ROOT[0], "name": ROOT[1], "version": VERSION}},
            "components": [{"group": g, "name": a, "version": VERSION} for g, a in (BOM, CLI, CRAC)]}
    entries = {path(ROOT, "-cyclonedx.json"): json.dumps(sbom).encode(),
               path(ROOT, "-api-inventory.txt"): b"format=1\nkey|vidocq.example|type=int\ngoal|io.vidocq:plugin:run\n"}
    for ga, source in ((ROOT, "pom.xml"), (BOM, "bom/pom.xml"), (CLI, "cli/pom.xml"), (CRAC, "crac/pom.xml")):
        entries[path(ga, ".pom")] = poms[source]
        if ga in (CLI, CRAC):
            entries[path(ga, ".jar")] = jar(ga)
            for suffix in ("-sources.jar", "-javadoc.jar"):
                entries[path(ga, suffix)] = archive("README", suffix)
    entries[path(CLI, "-cli.zip")] = distribution(entries[path(CLI, ".jar")])
    entries.update({name + ".asc": b"signature" for name in entries})
    return entries


class ReleaseEvidenceTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.plan = evidence.plan(reactor(), VERSION, RELEASE)
        self.entries = files()

    def verify(self):
        with patch.object(evidence, "verify_signature", return_value=evidence.SIGNER):
            return evidence.verify(self.plan, list(self.entries.items()), self.root / "public.gpg")

    def test_expected_files_are_derived_from_the_tag_not_from_the_bundle(self):
        self.assertEqual({ROOT, BOM, CLI, CRAC}, self.plan.projects)
        self.assertEqual({(*CLI, "jar", ""), (*CRAC, "jar", "")}, self.plan.managed)
        result = self.verify()
        self.assertEqual(len(self.entries) // 2, len(result))
        jar = path(CRAC, ".jar")
        self.assertEqual(hashlib.sha256(self.entries[jar]).hexdigest(), result[jar]["sha256"])
        self.assertEqual(evidence.SIGNER, result[jar]["signer"])

    def test_missing_payload_or_signature_cannot_pass(self):
        for missing in (path(CRAC, ".jar"), path(CLI, "-cli.zip.asc"), path(BOM, ".pom"),
                        path(ROOT, "-api-inventory.txt"), path(ROOT, "-cyclonedx.json.asc")):
            with self.subTest(missing=missing):
                del self.entries[missing]
                with self.assertRaises(evidence.Error) as error:
                    self.verify()
                self.assertIn(missing, str(error.exception))
                self.entries = files()

    def test_unexpected_or_duplicate_file_is_not_a_release(self):
        extra = path(("io.vidocq", "experiment"), ".jar")
        self.entries[extra] = b"test"
        with self.assertRaisesRegex(evidence.Error, "unexpected"):
            self.verify()
        entries = list(files().items())
        with self.assertRaisesRegex(evidence.Error, "duplicate"):
            evidence.verify(self.plan, entries + [entries[0]], self.root)

    def test_shade_attachment_is_required_only_when_the_tag_publishes_it(self):
        sources = reactor()
        sources["cli/pom.xml"] = pom(CLI, """
            <build><plugins><plugin><artifactId>maven-shade-plugin</artifactId><executions><execution>
              <configuration><shadedArtifactAttached>true</shadedArtifactAttached>
                <shadedClassifierName>shaded</shadedClassifierName></configuration>
            </execution></executions></plugin></plugins></build>""")
        self.plan = evidence.plan(sources, VERSION, RELEASE)
        with self.assertRaisesRegex(evidence.Error, "missing: .*shaded.jar"):
            self.verify()

    def test_mislabelled_files_and_inventories_fail_even_with_valid_signatures(self):
        sbom = path(ROOT, "-cyclonedx.json")
        invalid = json.loads(self.entries[sbom])
        invalid["components"].append(None)
        for name, wrong in (
                (path(CLI, ".pom"), pom(CRAC)),
                (path(CLI, ".jar"), jar(CRAC)),
                (path(CRAC, ".jar"), jar(CRAC, INPUT)),
                (path(CLI, ".jar"), b"not an archive"),
                (path(CRAC, "-sources.jar"), b"not an archive"),
                (path(CLI, "-cli.zip"), distribution(jar(CLI, INPUT))),
                (path(BOM, ".pom"), pom(BOM, kind="pom")),
                (sbom, self.entries[sbom].replace(b"RC1", b"RC2")),
                (sbom, b'{"bomFormat":"CycloneDX"}'),
                (sbom, json.dumps(invalid).encode()),
                (path(ROOT, "-api-inventory.txt"), b"format=1\n")):
            with self.subTest(name=name), patch.dict(self.entries, {name: wrong}):
                with self.assertRaises(evidence.Error) as error:
                    self.verify()
                self.assertIn(name, str(error.exception))

    def test_application_bom_must_manage_the_unclassified_crac_jar(self):
        name = path(BOM, ".pom")
        original = self.entries[name]
        crac = coordinates(CRAC).encode()
        for change in (b"<classifier>sources</classifier>", b"<type>pom</type>"):
            with self.subTest(change=change):
                self.entries[name] = original.replace(crac, crac + change)
                with self.assertRaisesRegex(evidence.Error, "BOM"):
                    self.verify()
                sources = reactor()
                sources["bom/pom.xml"] = self.entries[name]
                with self.assertRaisesRegex(evidence.Error, "CRaC"):
                    evidence.plan(sources, VERSION, RELEASE)

    def test_signature_status_requires_success_and_the_pinned_signing_subkey(self):
        for exit_code, signer in ((1, evidence.SIGNER), (0, "C" * 40), (0, "")):
            result = subprocess.CompletedProcess([], exit_code, f"[GNUPG:] VALIDSIG {signer} 2027-01-01".encode())
            with patch.object(subprocess, "run", return_value=result), self.assertRaises(evidence.Error):
                evidence.verify_signature("file.jar", b"jar", b"signature", self.root, self.root / "ring")

    def test_both_registries_match_the_recorded_bytes_including_the_signatures(self):
        receipt = self.verify()
        urls = {base + name: body for base in evidence.REGISTRIES.values() for name, body in self.entries.items()}
        with patch.object(evidence, "verify_signature", return_value=evidence.SIGNER):
            result = evidence.compare(self.plan, receipt, self.root, urls.get)
            self.assertEqual(receipt, result)
            for suffix in (".jar", ".jar.asc"):
                url = evidence.REGISTRIES["codefloe"] + path(CRAC, suffix)
                with patch.dict(urls, {url: b"different"}), self.assertRaisesRegex(evidence.Error, "codefloe"):
                    evidence.compare(self.plan, receipt, self.root, urls.get)
            del urls[evidence.REGISTRIES["central"] + path(BOM, ".pom")]
            with self.assertRaisesRegex(evidence.Error, "central"):
                evidence.compare(self.plan, receipt, self.root, urls.get)

    def test_an_incomplete_receipt_fails_before_any_network_call(self):
        receipt = self.verify()
        name = path(CRAC, ".pom")
        for field in ("signature_sha256", "sha256", "signer", None):
            with self.subTest(field=field):
                incomplete = dict(receipt)
                if field:
                    incomplete[name] = {k: v for k, v in receipt[name].items() if k != field}
                else:
                    del incomplete[name]
                with self.assertRaises(evidence.Error) as failure:
                    evidence.compare(self.plan, incomplete, self.root, self.fail)
                self.assertIn(name, str(failure.exception))

    @patch.object(evidence, "tag_commits", return_value=(RELEASE, INPUT))
    def test_the_signed_commit_is_not_the_dispatch_or_the_next_snapshot(self, _tag):
        gate = {"input_commit": INPUT, "passed": True, "runs": {
            "nightly.yml": {"commit": INPUT, "number": 31},
            "tck-nightly.yml": {"commit": INPUT, "number": 32}}}
        record = {"version": VERSION}
        evidence.record_provenance(record, gate, 33, False)
        self.assertEqual(INPUT, record["gate"]["input_commit"])
        self.assertEqual(RELEASE, record["release_commit"])
        self.assertEqual("v" + VERSION, record["tag"]["name"])
        self.assertEqual("pending", record["registries"]["central"]["status"])
        self.assertTrue(record["gate"]["runs"]["nightly.yml"]["url"].endswith("/actions/runs/31"))
        gate["input_commit"] = "e" * 40
        with self.assertRaises(evidence.Error):
            evidence.record_provenance({"version": VERSION}, gate, 33, False)

    def test_only_the_selected_gate_fields_are_kept_and_a_missing_run_is_not_green(self):
        gate = {"input_commit": INPUT, "passed": True, "runs": {
            "nightly.yml": {"commit": INPUT, "number": 1, "event_payload": "discard me"}}}
        with self.assertRaises(evidence.Error):
            evidence.gate_record(gate, False)
        gate["runs"]["tck-nightly.yml"] = {"number": 2, "commit": INPUT}
        self.assertNotIn("discard me", json.dumps(evidence.gate_record(gate, False)))


class ReleaseCommandTest(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        root = stack.enter_context(tempfile.TemporaryDirectory())
        stack.callback(os.chdir, Path.cwd())
        os.chdir(root)
        stack.enter_context(patch.object(evidence, "tag_commits", return_value=(RELEASE, INPUT)))
        stack.enter_context(patch.object(evidence, "tagged_plan", return_value=evidence.plan(reactor(), VERSION, RELEASE)))
        stack.enter_context(patch.object(evidence, "verify_signature", return_value=evidence.SIGNER))
        stack.enter_context(patch("urllib.request.urlopen", side_effect=AssertionError("unexpected network access")))
        entries = files()
        self.urls = {base + name: body for base in evidence.REGISTRIES.values() for name, body in entries.items()}
        self.fetch = stack.enter_context(patch.object(evidence.inventory, "central_get", side_effect=self.urls.get))
        Path("gate.json").write_text(json.dumps({"input_commit": INPUT, "passed": True, "runs": {
            "nightly.yml": {"commit": INPUT, "number": 10}, "tck-nightly.yml": {"commit": INPUT, "number": 11}}}))
        Path("target/central-publishing").mkdir(parents=True)
        Path(evidence.inventory.CURRENT).write_bytes(entries[path(ROOT, "-api-inventory.txt")])
        with zipfile.ZipFile("target/central-publishing/test.zip", "w") as bundle:
            for name, data in entries.items():
                bundle.writestr(name, data)
                dest = Path("stage") / name
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(data)
            bundle.writestr(path(CLI, ".jar.sha1"), b"registry generated")
        (dest.parent / "_remote.repositories").write_bytes(b"metadata")
        (dest.parent / "maven-metadata-local.xml").write_bytes(b"metadata")
        (dest.parent / "artifact.jar.lastUpdated").write_bytes(b"resolver cache")

    def invoke(self, command, *options, success=True):
        if command == "bundle":
            output, args = "bundle.json", ["--gate", "gate.json", "--run", "12"]
        else:
            output, args = "publication.json", ["--receipt", "bundle.json"]
        with redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()):
            result = evidence.main([command, "--version", VERSION, "--keyring", "ring",
                                    "--output", output, *args, *options])
        self.assertEqual(0 if success else 1, result)
        return json.loads(Path(output).read_text())

    def test_staging_zip_and_manual_replay_have_distinct_receipts(self):
        dry = self.invoke("bundle", "--staged", "stage")
        self.assertEqual("signed-install", dry["source"])
        self.assertEqual("local-only", dry["tag"]["status"])
        self.assertEqual("not-applicable", dry["registries"]["central"]["status"])
        self.invoke("published", success=False)
        verified = self.invoke("bundle")
        self.assertEqual("central-publishing", verified["source"])
        self.assertEqual(dry["files"], verified["files"])
        self.fetch.assert_not_called()
        result = self.invoke("published")
        self.assertEqual("publication-verified", result["status"])
        self.assertEqual(set(self.urls), {c.args[0] for c in self.fetch.call_args_list})
        self.assertTrue(all(r["status"] == "verified" for r in result["registries"].values()))
        self.assertEqual(verified, json.loads(Path("bundle.json").read_text()))
        self.assertEqual(hashlib.sha256(Path("bundle.json").read_bytes()).hexdigest(), result["bundle_receipt_sha256"])

    def test_interrupted_read_replaces_a_previous_success_without_copying_the_response(self):
        verified = self.invoke("bundle")
        self.invoke("published")
        self.fetch.side_effect = http.client.IncompleteRead(b"partial response")
        interrupted = self.invoke("published", success=False)
        self.assertEqual("failed", interrupted["status"])
        self.assertEqual(verified["gate"], interrupted["gate"])
        self.assertIn("central", interrupted["error"])
        self.assertNotIn("partial response", json.dumps(interrupted))

    def test_failed_bundle_keeps_its_provenance_but_cannot_be_replayed(self):
        verified = self.invoke("bundle")
        Path(evidence.inventory.CURRENT).write_bytes(b"other build")
        failure = self.invoke("bundle", success=False)
        self.assertEqual(RELEASE, failure["release_commit"])
        self.assertEqual(verified["gate"], failure["gate"])
        self.assertIn("api-inventory", failure["error"])
        self.assertNotIn("other build", json.dumps(failure))
        refused = self.invoke("published", success=False)
        self.assertEqual("failed", refused["status"])
        self.fetch.assert_not_called()

    def test_missing_tag_does_not_erase_the_gate(self):
        with patch.object(evidence, "tag_commits", side_effect=evidence.Error("missing local tag")):
            untagged = self.invoke("bundle", success=False)
        self.assertEqual("failed", untagged["status"])
        self.assertEqual(INPUT, untagged["gate"]["input_commit"])
        self.assertEqual(11, untagged["gate"]["runs"]["tck-nightly.yml"]["number"])
        self.assertTrue(untagged["release_run_url"].endswith("/actions/runs/12"))
        self.assertNotIn("release_commit", untagged)

    def test_failed_gate_only_allows_a_dry_run(self):
        Path("gate.json").write_text(json.dumps({"input_commit": INPUT, "passed": False, "runs": {}}))
        dry = self.invoke("bundle", "--staged", "stage")
        self.assertFalse(dry["gate"]["passed"])
        self.assertIn("gate", self.invoke("bundle", success=False)["error"])

    def test_dry_run_ignores_only_the_unpublished_projects_of_the_release_reactor(self):
        # clean install on a CI runner also installs the projects of CI-activated profiles, unsigned.
        for ga, suffix in ((CI_ONLY, ".pom"), (CI_ONLY, ".jar"), (TESTS, ".pom")):
            dest = Path("stage") / path(ga, suffix)
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(b"unsigned")
        self.assertEqual("bundle-verified", self.invoke("bundle", "--staged", "stage")["status"])
        incubated = Path("stage") / path(("io.vidocq", "experiment"), ".jar")
        incubated.parent.mkdir(parents=True)
        incubated.write_bytes(b"unsigned")
        self.assertIn("unexpected", self.invoke("bundle", "--staged", "stage", success=False)["error"])

    def test_malformed_receipt_is_a_reported_failure_without_a_download(self):
        valid = self.invoke("bundle")
        valid["gate"]["runs"] = None
        for original in ([], valid):
            with self.subTest(kind=type(original)):
                Path("bundle.json").write_text(json.dumps(original))
                self.assertEqual("failed", self.invoke("published", success=False)["status"])
        self.fetch.assert_not_called()


if __name__ == "__main__":
    unittest.main()
