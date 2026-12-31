#!/usr/bin/env python3
"""The API inventory of the build against the one of the last release (Vidocq/vidocq#288).

    api-inventory-compare.py [--root <reactor root>] [--current <file>] [--report <file>] [--excludes <file>]
                             [--baseline-file <file> [--baseline-version <label>]] [--fail-on-incompatible true|false]
    git diff --name-only <merge base> HEAD | api-inventory-compare.py --touches

The configuration keys and the Maven plugin goals and parameters are frozen within 1.x like the Java API, which
japicmp checks (vidocq-parent/API-COMPATIBILITY.md). Their inventory is target/api-inventory.txt of the build root,
written by `./mvnw -P api-inventory,'!incubator' -pl . -am package -DskipTests` and published with each release as
io.vidocq:vidocq-build:<version>:txt:api-inventory (vidocq-runtime/docs/api-inventory-design.md). This script diffs
the inventory of the build with the one of the baseline and classifies every change, compatible or not, as the
design's table says.

The baseline is the Java gate's: japicmp.baseline of vidocq-parent/pom.xml when it is set, otherwise the latest
release x.y.Z of io.vidocq:vidocq-build on Maven Central below the version of the build (a release candidate is not
one), read from repo1.maven.org with no Maven resolution. A baseline without an inventory (every release before
1.0.0-RC1) is a notice, nothing to compare; Central out of reach is a warning. Neither fails.

The exceptions are api-inventory-excludes.txt at the reactor root, `element | reason | date (yyyy-MM-dd)` per line,
the format of the japicmp-excludes.txt files (ApiExclusions of vidocq-build-info-maven-plugin), with the same
refusals: a line without a reason or with a bad date stops the script, in report mode too. The element is
key:<name>, goal:<groupId>:<artifactId>:<goal> (the goal and all its parameters) or
goal:<groupId>:<artifactId>:<goal>#<parameter>; no wildcard.

The report, target/api-inventory/compatibility.json of the build root, is what the API compatibility comment of
Vidocq/ci (sonar-analysis/api-compat-comment.py) reads:

    {"format": 1, "status": "compared" | "no-baseline" | "no-baseline-inventory" | "unavailable",
     "message": "...", "version": "<the build's>", "baseline": "<version>" | null, "failOnIncompatible": bool,
     "incompatible": [change], "excluded": [change + "reason", "date"], "compatible": [change],
     "unusedExclusions": [{"element", "reason", "date"}]}

where a change is {"element", "change", "before", "after"} ("before" and "after" are the facts or values as the
inventory writes them, null when absent). Exit 0, report mode (japicmp.fail-on-incompatible false, the property of
the Java gate: one flag for every surface) or nothing blocking; 1, failing mode and an incompatible change that no
exclusion lets through; 2, the comparison cannot run (no inventory built, an exclusion line refused).

With --touches, the changed paths on standard input, it prints `touches=true|false` for $GITHUB_OUTPUT: whether the
change set can change the inventory or its comparison, so that pr.yml regenerates it only then.
"""
import argparse
import datetime
import json
import os
import pathlib
import re
import sys
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

CENTRAL = "https://repo1.maven.org/maven2"
GROUP, ARTIFACT = "io.vidocq", "vidocq-build"
METADATA = "%s/%s/%s/maven-metadata.xml" % (CENTRAL, GROUP.replace(".", "/"), ARTIFACT)
FORMAT = "format=1"
EXCLUDES = "api-inventory-excludes.txt"
REPORT = "target/api-inventory/compatibility.json"
CURRENT = "target/api-inventory.txt"
GENERATE = "./mvnw -P api-inventory,'!incubator' -pl . -am package -DskipTests"
RELEASE = re.compile(r"^(\d+)\.(\d+)\.(\d+)$")
DATE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
# Every value an old type accepts, the new one accepts too: a change between these is compatible.
WIDENINGS = {("int", "long"), ("int", "double"), ("long", "double")}

# What the inventory reads, or what decides how it is compared (design, "What is implemented").
TOUCHING_FILES = {EXCLUDES, ".forgejo/scripts/api-inventory-compare.py", ".forgejo/workflows/pr.yml"}
TOUCHING_SUFFIXES = ("pom.xml", "/META-INF/vidocq/config-user-keys.properties", "/META-INF/maven/plugin.xml")
TOUCHING_FOLDERS = (".mvn/", "vidocq-runtime/vidocq-runtime-tooling/", "vidocq-runtime/vidocq-runtime-config-keys/",
                    "vidocq-parent/vidocq-build-info-maven-plugin/")


class CompareError(Exception):
    """The comparison cannot run."""


class FetchError(Exception):
    """Maven Central did not answer, or answered with an error other than 404."""


class Change:
    """One difference between two inventories."""

    def __init__(self, element, change, compatible, before=None, after=None):
        self.element, self.change, self.compatible, self.before, self.after = element, change, compatible, before, after

    def as_json(self):
        return {"element": self.element, "change": self.change, "before": self.before, "after": self.after}

    def __repr__(self):
        return "Change(%s, %s, %s)" % (self.element, self.change, self.compatible)


class Exclusion:
    """One reviewed line of api-inventory-excludes.txt."""

    def __init__(self, element, reason, date):
        self.element, self.reason, self.date = element, reason, date

    def covers(self, element):
        return element == self.element or element.startswith(self.element + "#")

    def as_json(self):
        return {"element": self.element, "reason": self.reason, "date": self.date}


# -- the inventory --------------------------------------------------------------------------------------------------

def _fields(line):
    """The fields of a line, split on the | that are not escaped, each unescaped (\\\\, \\| and \\n)."""
    fields, current, chars = [], [], iter(line)
    for char in chars:
        if char == "\\":
            escaped = next(chars, "")
            current.append("\n" if escaped == "n" else escaped)
        elif char == "|":
            fields.append("".join(current))
            current = []
        else:
            current.append(char)
    fields.append("".join(current))
    return fields


def _facts(fields, where):
    facts = {}
    for field in fields:
        name, sep, value = field.partition("=")
        if not sep or not name:
            raise CompareError("%s: '%s' is not a fact name=value" % (where, field))
        facts[name] = value
    return facts


def parse(text):
    """element -> facts (name -> value, in the order of the line), for key:<name>, goal:<g:a:goal>, goal:<…>#<param>."""
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    if not lines or lines[0].strip() != FORMAT:
        raise CompareError("the inventory starts with '%s', not %s" % (lines[0] if lines else "", FORMAT))
    elements = {}
    for number, line in enumerate(lines[1:], start=2):
        if not line.strip():
            continue
        where = "line %d" % number
        fields = _fields(line)
        if fields[0] == "key" and len(fields) >= 2 and fields[1]:
            element, facts = "key:" + fields[1], _facts(fields[2:], where)
        elif fields[0] == "goal" and len(fields) >= 2 and fields[1]:
            facts = _facts(fields[2:], where)
            if facts:
                if next(iter(facts)) != "param" or not facts["param"]:
                    raise CompareError("%s: a parameter line starts with param=<name>: %s" % (where, line))
                element = "goal:%s#%s" % (fields[1], facts.pop("param"))
            else:
                element = "goal:" + fields[1]
        else:
            raise CompareError("%s: neither a key nor a goal: %s" % (where, line))
        if element in elements:
            raise CompareError("%s: %s is listed twice" % (where, element))
        elements[element] = facts
    return elements


def _written(facts):
    return "|".join("%s=%s" % item for item in facts.items())


def _type_widens(old, new):
    old, new = old or "string", new or "string"
    if old == new or new == "string":
        return True
    if old.startswith("list:") and new.startswith("list:"):
        return _type_widens(old[5:], new[5:])
    return (old, new) in WIDENINGS


def _optional_fact(element, name, old, new, out, removing_is_compatible):
    """A fact whose absence means no restriction (when, ref) or no value (expression)."""
    if old == new:
        return
    if old is None:
        out.append(Change(element, name + " added", not removing_is_compatible, None, new))
    elif new is None:
        out.append(Change(element, name + " removed", removing_is_compatible, old, None))
    else:
        out.append(Change(element, name + " changed", False, old, new))


def _default(element, old, new, out):
    if old == new:
        return
    if old is None:
        out.append(Change(element, "default added", True, None, new))
    elif new is None:
        out.append(Change(element, "default removed", False, old, None))
    else:
        out.append(Change(element, "default changed", False, old, new))


def _required(element, old, new, out):
    old, new = old == "true", new == "true"
    if new and not old:
        out.append(Change(element, "made required", False, "false", "true"))
    elif old and not new:
        out.append(Change(element, "made optional", True, "true", "false"))


def _key_changes(element, old, new):
    out = []
    if old.get("type") != new.get("type") and (old.get("type") or "string") != (new.get("type") or "string"):
        widened = _type_widens(old.get("type"), new.get("type"))
        out.append(Change(element, "type widened" if widened else "type changed", widened,
                          old.get("type"), new.get("type")))
    old_values, new_values = old.get("values"), new.get("values")
    if old_values != new_values:
        if old_values is None:
            out.append(Change(element, "values restricted", False, None, new_values))
        elif new_values is None:
            out.append(Change(element, "values no longer restricted", True, old_values, None))
        else:
            before, after = old_values.split(","), new_values.split(",")
            removed = [v for v in before if v not in after]
            added = [v for v in after if v not in before]
            if removed:
                out.append(Change(element, "values removed", False, old_values, new_values))
            if added:
                out.append(Change(element, "values added", True, old_values, new_values))
    _default(element, old.get("default"), new.get("default"), out)
    _required(element, old.get("required"), new.get("required"), out)
    _optional_fact(element, "when", old.get("when"), new.get("when"), out, True)
    _optional_fact(element, "ref", old.get("ref"), new.get("ref"), out, True)
    if old.get("deprecated") != new.get("deprecated"):
        out.append(Change(element, "deprecated changed", True, old.get("deprecated"), new.get("deprecated")))
    known = {"type", "values", "default", "required", "when", "ref", "deprecated"}
    _unknown_facts(element, old, new, known, out)
    return out


def _param_changes(element, old, new):
    out = []
    if old.get("type") != new.get("type"):
        out.append(Change(element, "type changed", False, old.get("type"), new.get("type")))
    _required(element, old.get("required"), new.get("required"), out)
    _optional_fact(element, "property", old.get("property"), new.get("property"), out, False)
    _optional_fact(element, "expression", old.get("expression"), new.get("expression"), out, False)
    _default(element, old.get("default"), new.get("default"), out)
    _unknown_facts(element, old, new, {"type", "required", "property", "expression", "default"}, out)
    return out


def _unknown_facts(element, old, new, known, out):
    """A fact this script does not know is compared as written: any change of it is incompatible."""
    for name in sorted((set(old) | set(new)) - known):
        if old.get(name) != new.get(name):
            out.append(Change(element, name + " changed", False, old.get(name), new.get(name)))


def diff(old, new):
    """The changes from the inventory old to new (both from parse()), in the order of their elements."""
    out = []
    removed_goals = {e for e in old if e.startswith("goal:") and "#" not in e and e not in new}
    added_goals = {e for e in new if e.startswith("goal:") and "#" not in e and e not in old}
    for element in sorted(set(old) | set(new)):
        goal = element.split("#", 1)[0]
        if "#" in element and (goal in removed_goals or goal in added_goals):
            continue  # the goal's own line says it
        before, after = old.get(element), new.get(element)
        if before is None:
            required = after.get("required") == "true" and "default" not in after and "expression" not in after
            if "#" in element and required:
                out.append(Change(element, "added, required", False, None, _written(after)))
            else:
                out.append(Change(element, "added", True, None, _written(after)))
        elif after is None:
            out.append(Change(element, "removed", False, _written(before), None))
        elif element.startswith("key:"):
            out.extend(_key_changes(element, before, after))
        else:
            out.extend(_param_changes(element, before, after))
    return out


# -- the exclusions -------------------------------------------------------------------------------------------------

def read_exclusions(path):
    """The entries of api-inventory-excludes.txt, none when it does not exist; CompareError on a refused line."""
    path = pathlib.Path(path)
    if not path.is_file():
        return []
    entries = []
    for number, raw in enumerate(path.read_text(encoding="utf-8").split("\n"), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        entries.append(_exclusion("%s:%d" % (path.name, number), line))
    return entries


def _exclusion(where, line):
    fields = line.split("|")
    if len(fields) != 3:
        raise CompareError("%s: expected 'element | reason | date (yyyy-MM-dd)', found: %s" % (where, line))
    element, reason, date = (f.strip() for f in fields)
    if not element:
        raise CompareError("%s: the element is empty" % where)
    if not reason:
        raise CompareError("%s: %s has no reason; say why it is let through" % (where, element))
    if "*" in element or element.startswith("@"):
        raise CompareError("%s: '%s' is a blanket exclusion; name the key, the goal or the parameter"
                           % (where, element))
    if not re.match(r"^(key:[^#\s]+|goal:[^:#\s]+:[^:#\s]+:[^:#\s]+(#[^#\s]+)?)$", element):
        raise CompareError("%s: '%s' is neither key:<name> nor goal:<groupId>:<artifactId>:<goal>[#<parameter>]"
                           % (where, element))
    try:
        if not DATE.match(date):
            raise ValueError(date)
        datetime.date.fromisoformat(date)
    except ValueError:
        raise CompareError("%s: %s has no date yyyy-MM-dd, found '%s'" % (where, element, date)) from None
    return Exclusion(element, reason, date)


def apply_exclusions(changes, entries):
    """(incompatible changes no entry covers, [(change, entry)] let through, entries that cover nothing)."""
    blocking, excluded, used = [], [], set()
    for change in changes:
        if change.compatible:
            continue
        entry = next((e for e in entries if e.covers(change.element)), None)
        if entry is None:
            blocking.append(change)
        else:
            excluded.append((change, entry))
            used.add(id(entry))
    return blocking, excluded, [e for e in entries if id(e) not in used]


# -- the baseline ---------------------------------------------------------------------------------------------------

def _release(version):
    match = RELEASE.match(version.strip())
    return tuple(int(p) for p in match.groups()) if match else None


def latest_release(versions, current):
    """The highest x.y.Z below current (a release candidate is not a release; x.y.Z-SNAPSHOT is below x.y.Z)."""
    match = re.match(r"^(\d+)\.(\d+)\.(\d+)", current.strip())
    if not match:
        raise CompareError("the version of the build, '%s', is not x.y.Z[-qualifier]" % current)
    ceiling = tuple(int(p) for p in match.groups())
    releases = [r for r in (_release(v) for v in versions) if r is not None and r < ceiling]
    return ".".join(map(str, max(releases))) if releases else None


def baseline_version(configured, current, get):
    """(version, None), or (None, notice) when there is no release to compare with. FetchError: Central."""
    if configured:
        return configured, None
    metadata = get(METADATA)
    versions = []
    if metadata is not None:
        try:
            versions = [v.text.strip() for v in ET.fromstring(metadata).iter("version") if v.text]
        except ET.ParseError as error:
            raise FetchError("%s: %s" % (METADATA, error)) from error
    version = latest_release(versions, current)
    if version is None:
        return None, "no release of %s:%s before %s on Maven Central: nothing to compare" % (GROUP, ARTIFACT, current)
    return version, None


def inventory_url(version):
    return "%s/%s/%s/%s/%s-%s-api-inventory.txt" % (CENTRAL, GROUP.replace(".", "/"), ARTIFACT, version, ARTIFACT,
                                                    version)


def central_get(address):
    """The bytes at address, None on 404; FetchError when Central does not answer, after three more tries."""
    request = urllib.request.Request(address, headers={"User-Agent": "vidocq-ci-api-inventory"})
    for attempt in range(4):
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            if error.code == 404:
                return None
            if error.code < 500 or attempt == 3:
                raise FetchError("%s: HTTP %d" % (address, error.code)) from error
        except (urllib.error.URLError, TimeoutError) as error:
            if attempt == 3:
                raise FetchError("%s: %s" % (address, error)) from error
        time.sleep(5 * (attempt + 1))
    raise FetchError(address)  # not reached


# -- the reactor ----------------------------------------------------------------------------------------------------

def _pom(path):
    try:
        root = ET.parse(path).getroot()
    except (OSError, ET.ParseError) as error:
        raise CompareError("cannot read %s: %s" % (path, error)) from error
    ns = root.tag[1:root.tag.index("}")] if root.tag.startswith("{") else ""
    return root, (lambda name: "{%s}%s" % (ns, name) if ns else name)


def pom_property(path, name):
    root, q = _pom(path)
    found = root.find("%s/%s" % (q("properties"), q(name)))
    return (found.text or "").strip() if found is not None else ""


def pom_version(path):
    root, q = _pom(path)
    found = root.find(q("version"))
    if found is None or not (found.text or "").strip():
        raise CompareError("%s has no version" % path)
    return found.text.strip()


def touches(paths):
    """Whether a change set can change the inventory, or how it is compared."""
    for path in paths:
        path = path.strip()
        if path in TOUCHING_FILES or path.endswith(TOUCHING_SUFFIXES) or path.startswith(TOUCHING_FOLDERS):
            return True
    return False


# -- the run --------------------------------------------------------------------------------------------------------

def _summary(report, out):
    head = "API inventory against %s: " % (report["baseline"] or "no baseline")
    if report["status"] != "compared":
        return
    print(head + "%d incompatible, %d let through by %s, %d compatible change(s)"
          % (len(report["incompatible"]), len(report["excluded"]), EXCLUDES, len(report["compatible"])), file=out)
    level = "error" if report["failOnIncompatible"] else "warning"
    for change in report["incompatible"]:
        print("::%s title=API inventory::%s %s (was %s, now %s)" % (level, change["element"], change["change"],
                                                                   change["before"], change["after"]), file=out)
    for change in report["excluded"]:
        print("  let through: %s %s (%s, %s)" % (change["element"], change["change"], change["reason"],
                                                 change["date"]), file=out)
    for change in report["compatible"]:
        print("  compatible: %s %s" % (change["element"], change["change"]), file=out)
    for entry in report["unusedExclusions"]:
        print("::warning title=API inventory::%s: %s matches no incompatible change; remove the line"
              % (EXCLUDES, entry["element"]), file=out)


def main(argv, get=central_get, out=sys.stdout):
    parser = argparse.ArgumentParser(prog="api-inventory-compare.py", description=__doc__.split("\n\n")[0])
    parser.add_argument("--root", default=".")
    parser.add_argument("--current")
    parser.add_argument("--report")
    parser.add_argument("--excludes")
    parser.add_argument("--baseline-file")
    parser.add_argument("--baseline-version")
    parser.add_argument("--fail-on-incompatible", choices=["true", "false"])
    parser.add_argument("--touches", action="store_true")
    args = parser.parse_args(argv[1:])
    if args.touches:
        # Read every path before answering: leaving at the first touching one breaks the pipe of the writer (git diff),
        # and a change set larger than the pipe buffer then fails the step under pipefail with 141.
        paths = [line for line in sys.stdin.read().splitlines() if line.strip()]
        print("touches=" + str(touches(paths)).lower(), file=out)
        return 0
    root = pathlib.Path(args.root)
    current_file = pathlib.Path(args.current) if args.current else root / CURRENT
    report_file = pathlib.Path(args.report) if args.report else root / REPORT
    try:
        parent = root / "vidocq-parent" / "pom.xml"
        flag = args.fail_on_incompatible or pom_property(parent, "japicmp.fail-on-incompatible")
        fail = flag == "true"
        entries = read_exclusions(pathlib.Path(args.excludes) if args.excludes else root / EXCLUDES)
        if not current_file.is_file():
            raise CompareError("no %s: build it first, %s" % (current_file, GENERATE))
        current = parse(current_file.read_text(encoding="utf-8"))
        version = pom_version(root / "pom.xml")
        report = {"format": 1, "status": "compared", "message": "", "version": version, "baseline": None,
                  "failOnIncompatible": fail, "incompatible": [], "excluded": [], "compatible": [],
                  "unusedExclusions": []}
        baseline_text = None
        if args.baseline_file:
            report["baseline"] = args.baseline_version or pathlib.Path(args.baseline_file).name
            baseline_text = pathlib.Path(args.baseline_file).read_text(encoding="utf-8")
        else:
            try:
                baseline, notice = baseline_version(pom_property(parent, "japicmp.baseline"), version, get)
                report["baseline"] = baseline
                if baseline is None:
                    report["status"], report["message"] = "no-baseline", notice
                else:
                    fetched = get(inventory_url(baseline))
                    if fetched is None:
                        report["status"] = "no-baseline-inventory"
                        report["message"] = "no inventory in %s: nothing to compare" % baseline
                    else:
                        baseline_text = fetched.decode("utf-8")
            except FetchError as error:
                report["status"] = "unavailable"
                report["message"] = "Maven Central out of reach, the inventory is not compared: %s" % error
        if baseline_text is not None:
            try:
                old = parse(baseline_text)
            except CompareError as error:
                report["status"] = "unavailable"
                report["message"] = "the inventory of %s cannot be read: %s" % (report["baseline"], error)
                old = None
            if old is not None:
                changes = diff(old, current)
                blocking, excluded, unused = apply_exclusions(changes, entries)
                report["incompatible"] = [c.as_json() for c in blocking]
                report["excluded"] = [dict(c.as_json(), reason=e.reason, date=e.date) for c, e in excluded]
                report["compatible"] = [c.as_json() for c in changes if c.compatible]
                report["unusedExclusions"] = [e.as_json() for e in unused]
                report["message"] = "%d incompatible change(s)" % len(blocking)
    except CompareError as error:
        print("::error title=API inventory::%s" % error, file=out)
        return 2
    report_file.parent.mkdir(parents=True, exist_ok=True)
    report_file.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    if report["status"] == "unavailable":
        print("::warning title=API inventory::%s" % report["message"], file=out)
    elif report["status"] != "compared":
        print("::notice title=API inventory::%s" % report["message"], file=out)
    _summary(report, out)
    print("API inventory report: %s (%s mode)" % (report_file, "failing" if fail else "report"), file=out)
    return 1 if fail and report["incompatible"] else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
