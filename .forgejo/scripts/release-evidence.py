#!/usr/bin/env python3
"""Read-only evidence for a full Vidocq release. See README.md, 'Release evidence'."""
import argparse
import hashlib
import http.client
import importlib.util
import io
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import tarfile
import tempfile
from typing import NamedTuple
import xml.etree.ElementTree as ET
import zipfile


def sibling(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + ".py"))
    script = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(script)
    return script


publisher = sibling("publish-codefloe-maven")
inventory = sibling("api-inventory-compare")
patch = sibling("patch-plan")
gate = sibling("release-gate")

REPOSITORY = "https://codefloe.com/Vidocq/vidocq"
REGISTRIES = {"central": inventory.CENTRAL + "/", "codefloe": "https://codefloe.com/api/packages/Vidocq/maven/"}
# The Maven signing subkey pinned by the CLI's ReleaseSignature, not the key used for Git commits.
SIGNER = "5D56B5A942BEA8A712281903BD9D3DE367A4F3A1"
ROOT = ("io.vidocq", "vidocq-build")
BOM = ("io.vidocq.runtime", "vidocq-runtime-bom")
CLI = ("io.vidocq.runtime", "vidocq-runtime-cli")
CRAC = ("io.vidocq.runtime.extensions.essentials", "vidocq-runtime-crac-extension")


class Error(Exception):
    """A verification failure safe to report without the input data."""


class Plan(NamedTuple):
    version: str
    commit: str
    projects: set
    managed: set
    payloads: dict
    repackaged: set
    unpublished: set


def coordinates(pom):
    return tuple((pom.findtext("{*}" + key) or pom.findtext("{*}parent/{*}" + key) or "").strip()
                 for key in ("groupId", "artifactId", "version"))


def managed(pom, version):
    result = set()
    for dep in pom.findall("{*}dependencyManagement/{*}dependencies/{*}dependency"):
        group, name, declared = coordinates(dep)
        key = (group, name, dep.findtext("{*}type", "jar").strip(), dep.findtext("{*}classifier", "").strip())
        if declared != version or key in result:
            raise Error("wrong version or duplicate entry in the application BOM")
        result.add(key)
    return result


def on_release_runner(profile, profiles):
    """A profile of the release reactor: named by release-patch.json, or turned on by the CI=true that Forgejo sets."""
    if profile.findtext("{*}id") in profiles:
        return True
    condition = profile.find("{*}activation/{*}property")
    return (condition is not None and (condition.findtext("{*}name") or "").strip() == "env.CI"
            and (condition.findtext("{*}value") or "true").strip() == "true")


def plan(files, version, commit):
    """Walk the tagged reactor, including release profiles, independently of what made it into the bundle."""
    profiles = json.loads(files[patch.CONFIG])["profiles"]
    projects = {}

    def visit(folder):
        path = str(folder / "pom.xml")
        if path not in files or "vidocq-incubator" in folder.parts:
            raise Error(f"missing or excluded release project: {path}")
        pom = ET.fromstring(files[path])
        group, name, declared = coordinates(pom)
        ga = group, name
        if ga in projects:
            raise Error(f"duplicate project: {path}")
        parent = tuple(pom.findtext("{*}parent/{*}" + key) for key in ("groupId", "artifactId"))
        skip = pom.findtext("{*}properties/{*}maven.deploy.skip")
        if skip not in (None, "false", "true", "${vidocq.aggregator.deploy.skip}"):
            raise Error(f"unknown deployment rule in {path}")
        projects[ga] = (pom, parent, skip, declared)
        children = pom.findall("{*}modules/{*}module")
        for profile in pom.findall("{*}profiles/{*}profile"):
            if on_release_runner(profile, profiles):
                children.extend(profile.findall("{*}modules/{*}module"))
        for child in children:
            visit(folder / child.text.strip())

    visit(PurePosixPath("."))

    def skipped(ga):
        pom, parent, skip, _ = projects[ga]
        if pom.find("{*}build/{*}plugins/{*}plugin/{*}configuration/{*}skipPublishing[.='true']") is not None:
            return True
        if skip is not None:
            return skip != "false"
        return parent in projects and skipped(parent)

    # The build root signs and publishes its own POM and inventories, unlike its grouping POMs.
    published = {ga for ga in projects if ga == ROOT or not skipped(ga)}
    if not {ROOT, BOM, CLI, CRAC} <= published:
        raise Error("expected the build root, application BOM, CLI and CRaC extension")
    dependencies = managed(projects[BOM][0], version)
    if (*CRAC, "jar", "") not in dependencies or not {key[:2] for key in dependencies} <= published:
        raise Error("the application BOM must include CRaC and only published projects")
    payloads, repackaged = {}, set()
    for group, name in sorted(published):
        ga = group, name
        pom, _, _, declared = projects[ga]
        if declared != version:
            raise Error(f"unexpected version on {group}:{name}")
        prefix = f"{group.replace('.', '/')}/{name}/{version}/{name}-{version}"
        payloads[prefix + ".pom"] = ga
        if pom.findtext("{*}packaging", "jar") != "pom":
            for suffix in (".jar", "-sources.jar", "-javadoc.jar"):
                payloads[prefix + suffix] = ga
        # Chappe's CLI attaches a second JAR. Other projects use Shade to replace the main one.
        shade = "{*}build/{*}plugins/{*}plugin[{*}artifactId='maven-shade-plugin']"
        for cfg in pom.findall(shade + "/{*}executions/{*}execution/{*}configuration"):
            if cfg.findtext("{*}shadedArtifactAttached") == "true":
                classifier = cfg.findtext("{*}shadedClassifierName", "shaded")
                payloads[f"{prefix}-{classifier}.jar"] = ga
            else:
                repackaged.add(ga)
        if ga == ROOT:
            payloads[prefix + "-cyclonedx.json"] = ga
            payloads[prefix + "-api-inventory.txt"] = ga
        if ga == CLI:
            payloads[prefix + "-cli.zip"] = ga
    return Plan(version, commit, published, dependencies, payloads, repackaged, set(projects) - published)


def tagged_plan(commit, version):
    # release-maven may already have switched HEAD back to the next development version.
    archive = subprocess.check_output(["git", "archive", "--format=tar", commit, "--",
                                       ":(glob)**/pom.xml", patch.CONFIG], stderr=subprocess.PIPE)
    with tarfile.open(fileobj=io.BytesIO(archive)) as tar:
        return plan({entry.name: tar.extractfile(entry).read() for entry in tar if entry.isfile()}, version, commit)


def staged_entries(repository, version, unpublished):
    """Dry run: clean install has signed files, but verify does not create a central-publishing ZIP."""
    # clean install also installs, unsigned, the reactor projects that the release does not deploy.
    installed_only = {f"{group.replace('.', '/')}/{name}/{version}" for group, name in unpublished}
    for file in (repository / "io/vidocq").glob(f"**/{version}/*"):
        name = file.relative_to(repository).as_posix()
        if (file.is_file() and not name.endswith(".lastUpdated") and publisher.published_file(name)
                and name.rpartition("/")[0] not in installed_only):
            yield name, file.read_bytes()


def bundle_entries(root, version):
    entries, error = publisher.bundle_entries(root, version)
    if error:
        raise Error(error)
    return entries


def verify_signature(name, body, signature, work, keyring):
    # Never extract a bundle path or consult the user's default keyring.
    detached = work / "signature.asc"
    detached.write_bytes(signature)
    result = subprocess.run(["gpgv", "--homedir", str(work), "--keyring", str(keyring.resolve()),
                             "--status-fd=1", str(detached), "-"], input=body, capture_output=True, timeout=60)
    signers = [line.split()[2] for line in result.stdout.splitlines() if line.startswith(b"[GNUPG:] VALIDSIG ")]
    if result.returncode or signers != [SIGNER.encode("ascii")]:
        raise Error(f"{name}.asc: expected a valid signature by the approved release subkey")
    return SIGNER


def check_jar(expected, ga, name, jar):
    """A valid signature alone does not bind the bytes to their Maven filename."""
    group, artifact = ga
    identity = f"META-INF/vidocq/build-info/{artifact}.properties"
    pom = f"META-INF/maven/{group}/{artifact}/pom.properties"
    # A replacement Shade JAR (the OpenTelemetry repackagings) can omit both descriptors.
    if identity not in jar.namelist() and pom not in jar.namelist() and ga not in expected.repackaged:
        raise Error(f"missing embedded project identity: {name}")
    for entry, wanted in (
            (identity, {"git.build.version": expected.version, "git.commit.id.abbrev": expected.commit[:8]}),
            (pom, {"groupId": group, "artifactId": artifact, "version": expected.version})):
        if entry in jar.namelist():
            lines = jar.read(entry).decode("iso-8859-1").splitlines()
            values = dict(line.split("=", 1) for line in lines if "=" in line)
            if not wanted.items() <= values.items():
                raise Error(f"wrong embedded project identity: {name}")


def check_sbom(expected, name, data):
    doc = json.loads(data)
    subject = doc["metadata"]["component"]
    identity = subject["group"], subject["name"], subject["version"]
    if doc["bomFormat"] != "CycloneDX" or identity != (*ROOT, expected.version):
        raise Error(f"wrong aggregate SBOM identity: {name}")
    actual = set()
    for component in doc["components"]:
        if not isinstance(component, dict) or not isinstance(component.get("group", ""), str):
            raise Error(f"invalid aggregate SBOM component: {name}")
        group = component.get("group", "")
        if group == "io.vidocq" or group.startswith("io.vidocq."):
            actual.add((group, component["name"], component["version"]))
    if actual != {(*project, expected.version) for project in expected.projects - {ROOT}}:
        raise Error(f"aggregate SBOM does not describe the published reactor: {name}")


def check_payload(expected, name, files):
    ga = expected.payloads[name]
    data = files[name]
    if not data:
        raise Error(f"empty file: {name}")
    try:
        if name.endswith((".jar", ".zip")):
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                if not any(not item.is_dir() for item in archive.infolist()) or archive.testzip() is not None:
                    raise Error(f"invalid archive: {name}")
                if name.endswith(f"/{ga[1]}-{expected.version}.jar"):
                    check_jar(expected, ga, name, archive)
                elif name.endswith("-cli.zip"):
                    cli = name.removesuffix("-cli.zip") + ".jar"
                    embedded = "modules/" + PurePosixPath(cli).name
                    if archive.namelist().count(embedded) != 1 or archive.read(embedded) != files[cli]:
                        raise Error(f"embedded CLI in {name} differs from {cli}")
        elif name.endswith(".pom"):
            pom = ET.fromstring(data)
            if coordinates(pom) != (*ga, expected.version):
                raise Error(f"wrong POM coordinates: {name}")
            if ga == BOM and managed(pom, expected.version) != expected.managed:
                raise Error(f"application BOM differs from the tag: {name}")
        elif name.endswith("-cyclonedx.json"):
            check_sbom(expected, name, data)
        elif name.endswith("-api-inventory.txt"):
            facts = inventory.parse(data.decode("utf-8"))
            if not all(any(key.startswith(kind) for key in facts) for kind in ("key:", "goal:")):
                raise Error(f"expected keys and plugin goals in {name}")
    except (ET.ParseError, ValueError, KeyError, TypeError, zipfile.BadZipFile, inventory.CompareError) as error:
        raise Error(f"invalid release metadata: {name}") from error


def check_names(expected, actual):
    missing = expected - actual
    if missing:
        raise Error("missing: " + ", ".join(sorted(missing)[:5]))
    unexpected = actual - expected
    if unexpected:
        raise Error("unexpected: " + ", ".join(sorted(unexpected)[:5]))


def verify(expected, entries, keyring):
    files = {}
    for name, body in entries:
        if name in files:
            raise Error(f"duplicate bundle entry: {name}")
        files[name] = body
    names = set(expected.payloads)
    check_names(names | {name + ".asc" for name in names}, set(files))
    result = {}
    with tempfile.TemporaryDirectory() as work:
        for name in expected.payloads:
            data, signature = files[name], files[name + ".asc"]
            signer = verify_signature(name, data, signature, Path(work), keyring)
            check_payload(expected, name, files)
            result[name] = {"sha256": hashlib.sha256(data).hexdigest(),
                            "signature_sha256": hashlib.sha256(signature).hexdigest(), "signer": signer}
    return result


def check_receipt(expected, receipt):
    if not isinstance(receipt, dict):
        raise Error("expected the files of the verified bundle")
    check_names(set(expected.payloads), set(receipt))
    for name, record in receipt.items():
        if not isinstance(record, dict) or record.get("signer") != SIGNER:
            raise Error(f"missing or unapproved signing identity: {name}")
        for field in ("sha256", "signature_sha256"):
            digest = record.get(field)
            if not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest):
                raise Error(f"missing or invalid {field}: {name}")


def compare(expected, receipt, keyring, get=None):
    """Both registries must match the original evidence, not just each other."""
    check_receipt(expected, receipt)
    if get is None:
        get = inventory.central_get
    entries = []
    for name in sorted(expected.payloads):
        record = receipt[name]
        for suffix, field in (("", "sha256"), (".asc", "signature_sha256")):
            path = name + suffix
            for registry, base in REGISTRIES.items():
                try:
                    data = get(base + path)
                except (inventory.FetchError, http.client.HTTPException, OSError) as error:
                    raise Error(f"{registry}: cannot read {path}") from error
                if data is None or hashlib.sha256(data).hexdigest() != record[field]:
                    raise Error(f"{registry}: missing or mismatched {path}")
            entries.append((path, data))
    return verify(expected, entries, keyring)


def tag_commits(version):
    """release-maven makes one version commit on top of the checkout that passed the gate."""
    try:
        line, = gate.git("rev-list", "--parents", "-1", f"refs/tags/v{version}^{{commit}}")
        release, parent = line.split()
        return release, parent
    except (subprocess.CalledProcessError, ValueError) as error:
        raise Error(f"expected a local v{version} tag on a single-parent release commit") from error


def run_url(number):
    if type(number) is not int or number < 1:
        raise Error("missing Forgejo run number")
    return f"{REPOSITORY}/actions/runs/{number}"


def gate_record(decision, dry_run):
    checkout = decision["input_commit"]
    if not re.fullmatch(r"[0-9a-f]{40}", checkout):
        raise Error("missing release gate input commit")
    passed = decision["passed"] is True
    runs = {}
    if passed:
        selected = decision["runs"]
        if not isinstance(selected, dict) or not all(isinstance(item, dict) for item in selected.values()):
            raise Error("invalid release gate runs")
        base = selected.get("nightly.yml", {}).get("commit", "")
        if not re.fullmatch(r"[0-9a-f]{40}", base):
            raise Error("missing Nightly build commit")
        required = dict.fromkeys(gate.REQUIRED, base)
        if base != checkout:
            required[gate.PUSH_BUILD] = checkout
        for workflow, commit in required.items():
            item = selected.get(workflow, {})
            if item.get("commit") != commit:
                raise Error(f"missing or inconsistent gate run: {workflow}")
            number = item.get("number")
            runs[workflow] = {"commit": commit, "number": number, "url": run_url(number)}
    elif not dry_run:
        raise Error("no successful release gate")
    return {"input_commit": checkout, "passed": passed, "runs": runs}


def record_provenance(report, decision, run, dry_run):
    # Retain the gate and the run even when the action stopped before creating the tag.
    version = report["version"]
    report.update(dry_run=dry_run, release_run=run, release_run_url=run_url(run))
    report["gate"] = gate_record(decision, dry_run)
    report["registries"] = {key: {"base_url": base, "status": "not-applicable" if dry_run else "pending"}
                            for key, base in REGISTRIES.items()}
    release, parent = tag_commits(version)
    if parent != report["gate"]["input_commit"]:
        raise Error(f"v{version} is not based on the gate input")
    report["release_commit"] = release
    report["tag"] = {"name": "v" + version, "status": "local-only" if dry_run else "matched"}
    if not dry_run:
        report["tag"]["url"] = f"{REPOSITORY}/src/tag/v{version}"


def inspect_bundle(args, report):
    dry_run = args.staged is not None
    decision = json.loads(args.gate.read_text(encoding="utf-8"))
    record_provenance(report, decision, args.run, dry_run)
    report["source"] = "signed-install" if dry_run else "central-publishing"
    expected = tagged_plan(report["release_commit"], args.version)
    entries = (staged_entries(args.staged, args.version, expected.unpublished) if dry_run
               else bundle_entries(Path("."), args.version))
    files = verify(expected, entries, args.keyring)
    # Unlike a POM or the SBOM, the API inventory has no version field of its own.
    api = next(name for name in expected.payloads if name.endswith("-api-inventory.txt"))
    generated = Path(inventory.CURRENT)
    if not generated.is_file() or hashlib.sha256(generated.read_bytes()).hexdigest() != files[api]["sha256"]:
        raise Error(f"{api} does not match the inventory generated by this build")
    report.update(files=files, status="bundle-verified")


def publication(args, report):
    raw = args.receipt.read_bytes()
    original = json.loads(raw)
    if (not isinstance(original, dict) or original.get("schema") != 1 or original.get("version") != args.version
            or original.get("status") != "bundle-verified" or original.get("dry_run") is not False
            or original.get("source") != "central-publishing"):
        raise Error("expected the verified bundle receipt of a real release of this version")
    report["bundle_receipt_sha256"] = hashlib.sha256(raw).hexdigest()
    record_provenance(report, original["gate"], original["release_run"], False)
    if report["release_commit"] != original["release_commit"] or report["tag"] != original["tag"]:
        raise Error("tag differs from the release receipt")
    expected = tagged_plan(report["release_commit"], args.version)
    report["files"] = compare(expected, original["files"], args.keyring)
    for registry in report["registries"].values():
        registry["status"] = "verified"
    report["status"] = "publication-verified"


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    bundle = commands.add_parser("bundle", help="verify the signed build in the Release job")
    bundle.add_argument("--gate", type=Path, required=True)
    bundle.add_argument("--run", type=int, required=True, help="Forgejo release run number")
    bundle.add_argument("--staged", type=Path, help="dry run only: isolated Maven installation instead of the ZIP")
    published = commands.add_parser("published", help="compare both public registries with a retained receipt")
    published.add_argument("--receipt", type=Path, required=True)
    for command in (bundle, published):
        command.add_argument("--version", required=True)
        command.add_argument("--keyring", type=Path, required=True, help="exported public GnuPG keyring for gpgv")
        command.add_argument("--output", type=Path, required=True)
    args = parser.parse_args(argv)
    if not re.fullmatch(r"\d+\.\d+\.0(?:-RC\d+)?", args.version):
        parser.error("expected a full release version x.y.0 or x.y.0-RCn")
    if args.command == "published" and args.receipt.resolve() == args.output.resolve():
        parser.error("keep the bundle receipt separate from the publication result")
    report = {"schema": 1, "version": args.version}
    try:
        if args.command == "bundle":
            inspect_bundle(args, report)
        else:
            publication(args, report)
    except (Error, OSError, ValueError, KeyError, TypeError, ET.ParseError, subprocess.SubprocessError,
            tarfile.TarError, zipfile.BadZipFile, inventory.FetchError) as error:
        # No raw parser messages, HTTP responses, execution logs or event payloads in the evidence.
        detail = str(error) if isinstance(error, Error) else type(error).__name__
        report.update(status="failed", check=args.command, error=detail)
        print(f"release evidence: {detail}", file=sys.stderr)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    if report["status"] == "failed":
        return 1
    print(f'{args.version}: {report["status"]}, {len(report["files"])} signed files; {args.output}')
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
