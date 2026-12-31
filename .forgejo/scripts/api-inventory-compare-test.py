#!/usr/bin/env python3
"""Tests of api-inventory-compare.py, offline: Maven Central is a dictionary, the reactor a temporary folder.

    python3 -I .forgejo/scripts/api-inventory-compare-test.py
"""
import importlib.util
import io
import json
import pathlib
import shlex
import subprocess
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True  # no __pycache__ next to the scripts

HERE = pathlib.Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("api_inventory_compare", HERE / "api-inventory-compare.py")
compare = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(compare)

PLUGIN = "io.vidocq.runtime:vidocq-runtime-maven-plugin"
NS = 'xmlns="http://maven.apache.org/POM/4.0.0"'
METADATA = "https://repo1.maven.org/maven2/io/vidocq/vidocq-build/maven-metadata.xml"


def inventory(*lines):
    return "format=1\n" + "".join(line + "\n" for line in sorted(lines))


def inventory_url(version):
    return "https://repo1.maven.org/maven2/io/vidocq/vidocq-build/%s/vidocq-build-%s-api-inventory.txt" % (
        version, version)


def metadata(*versions):
    return ("<metadata><groupId>io.vidocq</groupId><artifactId>vidocq-build</artifactId><versioning><versions>%s"
            "</versions></versioning></metadata>" % "".join("<version>%s</version>" % v for v in versions)).encode()


def changes(old, new):
    return compare.diff(compare.parse(old), compare.parse(new))


def kinds(found, compatible):
    return sorted((c.element, c.change) for c in found if c.compatible == compatible)


class ParseTest(unittest.TestCase):

    def test_reads_keys_goals_and_parameters(self):
        parsed = compare.parse(inventory(
            "key|vidocq.devconsole.port|type=int|default=8888",
            "goal|%s:dev" % PLUGIN,
            "goal|%s:dev|param=debounceMillis|type=long|required=false|property=vidocq.dev.debounceMillis|default=250"
            % PLUGIN))
        self.assertEqual({"type": "int", "default": "8888"}, parsed["key:vidocq.devconsole.port"])
        self.assertEqual({}, parsed["goal:%s:dev" % PLUGIN])
        self.assertEqual("vidocq.dev.debounceMillis", parsed["goal:%s:dev#debounceMillis" % PLUGIN]["property"])

    def test_unescapes_the_separator_the_backslash_and_the_line_break(self):
        parsed = compare.parse(inventory(r"key|a.b|default=x\|y\\z\nw"))
        self.assertEqual("x|y\\z\nw", parsed["key:a.b"]["default"])

    def test_refuses_another_format(self):
        with self.assertRaisesRegex(compare.CompareError, "format=2"):
            compare.parse("format=2\nkey|a|type=int\n")

    def test_refuses_an_unknown_line(self):
        with self.assertRaisesRegex(compare.CompareError, "line 2"):
            compare.parse("format=1\nbean|a\n")


class KeyChangesTest(unittest.TestCase):

    def test_added_key_is_compatible_and_removed_key_is_not(self):
        found = changes(inventory("key|a|type=int"), inventory("key|b|type=int"))
        self.assertEqual([("key:a", "removed")], kinds(found, False))
        self.assertEqual([("key:b", "added")], kinds(found, True))

    def test_a_narrowed_type_is_incompatible_a_widened_one_is_not(self):
        found = changes(inventory("key|a|type=string", "key|b|type=int", "key|c|type=int", "key|d|type=list:int"),
                        inventory("key|a|type=boolean", "key|b|type=boolean", "key|c|type=long",
                                  "key|d|type=list:string"))
        self.assertEqual([("key:a", "type changed"), ("key:b", "type changed")], kinds(found, False))
        self.assertEqual([("key:c", "type widened"), ("key:d", "type widened")], kinds(found, True))

    def test_a_key_without_type_is_a_string(self):
        self.assertEqual([("key:a", "type changed")],
                         kinds(changes(inventory("key|a"), inventory("key|a|type=int")), False))
        self.assertEqual([], changes(inventory("key|a"), inventory("key|a|type=string")))

    def test_values(self):
        found = changes(inventory("key|a|values=x,y", "key|b|values=x", "key|c", "key|d|values=x"),
                        inventory("key|a|values=x", "key|b|values=x,y", "key|c|values=x", "key|d"))
        self.assertEqual([("key:a", "values removed"), ("key:c", "values restricted")], kinds(found, False))
        self.assertEqual([("key:b", "values added"), ("key:d", "values no longer restricted")], kinds(found, True))

    def test_defaults(self):
        found = changes(inventory("key|a|default=1", "key|b|default=1", "key|c"),
                        inventory("key|a|default=2", "key|b", "key|c|default=1"))
        self.assertEqual([("key:a", "default changed"), ("key:b", "default removed")], kinds(found, False))
        self.assertEqual([("key:c", "default added")], kinds(found, True))

    def test_required_when_ref_and_deprecated(self):
        found = changes(inventory("key|a", "key|b|required=true", "key|c", "key|d|when=t=s", "key|e|when=t=s",
                                  "key|f", "key|g|ref=listener", "key|h"),
                        inventory("key|a|required=true", "key|b", "key|c|when=t=s", "key|d", "key|e|when=t=x",
                                  "key|f|ref=listener", "key|g", "key|h|deprecated=true"))
        self.assertEqual([("key:a", "made required"), ("key:c", "when added"), ("key:e", "when changed"),
                          ("key:f", "ref added")], kinds(found, False))
        self.assertEqual([("key:b", "made optional"), ("key:d", "when removed"), ("key:g", "ref removed"),
                          ("key:h", "deprecated changed")], kinds(found, True))

    def test_an_unchanged_inventory_has_no_change(self):
        text = inventory("key|a|type=int|default=1", "goal|%s:dev" % PLUGIN)
        self.assertEqual([], changes(text, text))


class GoalChangesTest(unittest.TestCase):

    GOAL = "goal|%s:dev" % PLUGIN

    def param(self, facts):
        return "%s|param=p|%s" % (self.GOAL, facts)

    def test_goal_added_and_removed_its_parameters_with_it(self):
        found = changes(inventory(self.GOAL, self.param("type=int|required=false")),
                        inventory("goal|%s:run" % PLUGIN))
        self.assertEqual([("goal:%s:dev" % PLUGIN, "removed")], kinds(found, False))
        self.assertEqual([("goal:%s:run" % PLUGIN, "added")], kinds(found, True))

    def test_parameter_added(self):
        found = changes(inventory(self.GOAL),
                        inventory(self.GOAL, self.GOAL + "|param=a|type=int|required=false",
                                  self.GOAL + "|param=b|type=int|required=true|default=1",
                                  self.GOAL + "|param=c|type=int|required=true"))
        self.assertEqual([("goal:%s:dev#c" % PLUGIN, "added, required")], kinds(found, False))
        self.assertEqual([("goal:%s:dev#a" % PLUGIN, "added"), ("goal:%s:dev#b" % PLUGIN, "added")],
                         kinds(found, True))

    def test_parameter_removed_or_retyped(self):
        found = changes(inventory(self.GOAL, self.param("type=int|required=false"),
                                  self.GOAL + "|param=q|type=int|required=false"),
                        inventory(self.GOAL, self.param("type=long|required=false")))
        self.assertEqual([("goal:%s:dev#p" % PLUGIN, "type changed"), ("goal:%s:dev#q" % PLUGIN, "removed")],
                         kinds(found, False))

    def test_property_expression_default_and_required(self):
        element = "goal:%s:dev#p" % PLUGIN
        cases = [
            ("type=int|required=false|property=a", "type=int|required=false|property=b", False, "property changed"),
            ("type=int|required=false|property=a", "type=int|required=false", False, "property removed"),
            ("type=int|required=false", "type=int|required=false|property=a", True, "property added"),
            ("type=int|required=false|expression=${x}/y", "type=int|required=false|expression=${x}/z", False,
             "expression changed"),
            ("type=int|required=false|default=1", "type=int|required=false|default=2", False, "default changed"),
            ("type=int|required=false", "type=int|required=false|default=2", True, "default added"),
            ("type=int|required=false", "type=int|required=true", False, "made required"),
            ("type=int|required=true", "type=int|required=false", True, "made optional"),
        ]
        for old, new, compatible, change in cases:
            with self.subTest(change=change):
                found = changes(inventory(self.GOAL, self.param(old)), inventory(self.GOAL, self.param(new)))
                self.assertEqual([(element, change)], kinds(found, compatible))
                self.assertEqual([], kinds(found, not compatible))


class ExclusionsTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.file = pathlib.Path(self.tmp.name) / "api-inventory-excludes.txt"

    def tearDown(self):
        self.tmp.cleanup()

    def read(self, text):
        self.file.write_text(text, encoding="utf-8")
        return compare.read_exclusions(self.file)

    def test_no_file_no_entry(self):
        self.assertEqual([], compare.read_exclusions(self.file))

    def test_reads_entries_and_skips_comments(self):
        entries = self.read("# element | reason | date (yyyy-MM-dd)\n\n"
                            "key:vidocq.a | renamed vidocq.b, forRemoval since 1.1 (#12) | 2027-03-01\n"
                            "goal:%s:dev#p | (#13) | 2027-03-02\n" % PLUGIN)
        self.assertEqual(["key:vidocq.a", "goal:%s:dev#p" % PLUGIN], [e.element for e in entries])
        self.assertEqual("renamed vidocq.b, forRemoval since 1.1 (#12)", entries[0].reason)

    def test_refuses_what_api_exclusions_refuses(self):
        for line, message in [
            ("key:a | why", "expected 'element \\| reason \\| date"),
            ("key:a | why | 2027-01-01 | more", "expected 'element \\| reason \\| date"),
            (" | why | 2027-01-01", "the element is empty"),
            ("key:a |  | 2027-01-01", "key:a has no reason"),
            ("key:a | why | 2027-02-30", "key:a has no date yyyy-MM-dd, found '2027-02-30'"),
            ("key:a | why | 20270101", "has no date yyyy-MM-dd"),
            ("key:a | why | ", "has no date yyyy-MM-dd"),
            ("vidocq.a | why | 2027-01-01", "neither key:<name> nor goal:"),
            ("key:vidocq.* | why | 2027-01-01", "blanket exclusion"),
            ("goal:* | why | 2027-01-01", "blanket exclusion"),
        ]:
            with self.subTest(line=line):
                with self.assertRaisesRegex(compare.CompareError, "api-inventory-excludes.txt:2: .*" + message):
                    self.read("# header\n" + line + "\n")

    def test_an_exclusion_lets_its_element_through_and_a_goal_covers_its_parameters(self):
        found = changes(inventory("key|a|type=int", "key|b|type=int", "goal|%s:dev" % PLUGIN,
                                  "goal|%s:dev|param=p|type=int|required=false" % PLUGIN),
                        inventory("key|b|type=boolean", "goal|%s:dev" % PLUGIN))
        entries = self.read("key:a | gone (#1) | 2027-01-01\ngoal:%s:dev | (#2) | 2027-01-01\n"
                            "key:z | stale (#3) | 2027-01-01\n" % PLUGIN)
        blocking, excluded, unused = compare.apply_exclusions(found, entries)
        self.assertEqual(["key:b"], [c.element for c in blocking])
        self.assertEqual([("goal:%s:dev#p" % PLUGIN, "(#2)"), ("key:a", "gone (#1)")],
                         [(c.element, e.reason) for c, e in excluded])
        self.assertEqual(["key:z"], [e.element for e in unused])


class BaselineTest(unittest.TestCase):

    def test_the_latest_release_before_the_current_version(self):
        versions = ["0.4.0", "0.5.0", "0.5.1", "0.6.0-RC1", "0.6.0", "0.10.0-RC1", "1.0.0"]
        self.assertEqual("0.5.1", compare.latest_release(versions, "0.6.0-SNAPSHOT"))
        self.assertEqual("0.6.0", compare.latest_release(versions, "0.6.1-SNAPSHOT"))
        self.assertEqual("0.6.0", compare.latest_release(versions, "0.10.0-SNAPSHOT"))
        self.assertEqual("1.0.0", compare.latest_release(versions, "1.0.1"))
        self.assertIsNone(compare.latest_release(["0.6.0-RC1"], "0.6.0-SNAPSHOT"))

    def test_a_configured_baseline_wins(self):
        get = {}.get
        self.assertEqual(("1.0.0-RC1", None), compare.baseline_version("1.0.0-RC1", "1.0.0-SNAPSHOT", get))

    def test_the_latest_release_from_central(self):
        get = {METADATA: metadata("0.4.0", "0.5.0", "0.6.0-RC1")}.get
        self.assertEqual(("0.5.0", None), compare.baseline_version("", "0.6.0-SNAPSHOT", get))

    def test_no_release_yet(self):
        version, notice = compare.baseline_version("", "0.6.0-SNAPSHOT", {}.get)
        self.assertIsNone(version)
        self.assertIn("no release of io.vidocq:vidocq-build before 0.6.0-SNAPSHOT", notice)


class RunTest(unittest.TestCase):
    """main() on a reactor in a temporary folder: the poms, the inventory just built, the exclusion file."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.tmp.name)
        (self.root / "vidocq-parent").mkdir()
        (self.root / "target").mkdir()
        self.reactor(baseline="", fail="false")
        self.current(inventory("key|a|type=int", "key|b|type=int"))
        self.out = io.StringIO()

    def tearDown(self):
        self.tmp.cleanup()

    def reactor(self, baseline, fail, version="0.6.0-SNAPSHOT"):
        (self.root / "pom.xml").write_text(
            "<project %s><groupId>io.vidocq</groupId><artifactId>vidocq-build</artifactId><version>%s</version>"
            "<properties><japicmp.fail-on-incompatible>ignored</japicmp.fail-on-incompatible></properties>"
            "</project>" % (NS, version), encoding="utf-8")
        (self.root / "vidocq-parent" / "pom.xml").write_text(
            "<project %s><artifactId>vidocq-parent</artifactId><version>%s</version><properties>"
            "<japicmp.fail-on-incompatible>%s</japicmp.fail-on-incompatible>"
            "<japicmp.baseline>%s</japicmp.baseline></properties></project>" % (NS, version, fail, baseline),
            encoding="utf-8")

    def current(self, text):
        (self.root / "target" / "api-inventory.txt").write_text(text, encoding="utf-8")

    def run_main(self, central, *args):
        def get(url):
            value = central.get(url)
            if isinstance(value, Exception):
                raise value
            return value
        return compare.main(["api-inventory-compare.py", "--root", str(self.root), *args], get=get, out=self.out)

    def report(self):
        return json.loads((self.root / "target" / "api-inventory" / "compatibility.json").read_text(encoding="utf-8"))

    def test_no_inventory_in_the_baseline_is_a_notice(self):
        code = self.run_main({METADATA: metadata("0.5.0")})
        self.assertEqual(0, code)
        report = self.report()
        self.assertEqual("no-baseline-inventory", report["status"])
        self.assertEqual("0.5.0", report["baseline"])
        self.assertIn("no inventory in 0.5.0: nothing to compare", self.out.getvalue())
        self.assertNotIn("::warning", self.out.getvalue())

    def test_central_outage_is_a_warning(self):
        code = self.run_main({METADATA: compare.FetchError("HTTP 503")})
        self.assertEqual(0, code)
        self.assertEqual("unavailable", self.report()["status"])
        self.assertIn("::warning", self.out.getvalue())

    def test_report_mode_lists_the_incompatible_changes_and_never_fails(self):
        code = self.run_main({METADATA: metadata("0.5.0"),
                              inventory_url("0.5.0"): inventory("key|a|type=int", "key|c|type=int").encode()})
        self.assertEqual(0, code)
        report = self.report()
        self.assertEqual("compared", report["status"])
        self.assertFalse(report["failOnIncompatible"])
        self.assertEqual([{"element": "key:c", "change": "removed", "before": "type=int", "after": None}],
                         report["incompatible"])
        self.assertEqual([{"element": "key:b", "change": "added", "before": None, "after": "type=int"}],
                         report["compatible"])

    def test_failing_mode_fails_on_an_incompatible_change(self):
        self.reactor(baseline="", fail="true")
        central = {METADATA: metadata("0.5.0"), inventory_url("0.5.0"): inventory("key|c|type=int").encode()}
        self.assertEqual(1, self.run_main(central))
        self.assertTrue(self.report()["failOnIncompatible"])

    def test_failing_mode_lets_an_excluded_change_through(self):
        self.reactor(baseline="1.0.0-RC1", fail="true")
        (self.root / "api-inventory-excludes.txt").write_text(
            "key:c | renamed b, forRemoval since 1.0 (#9) | 2027-02-01\n", encoding="utf-8")
        central = {inventory_url("1.0.0-RC1"): inventory("key|a|type=int", "key|c|type=int").encode()}
        self.assertEqual(0, self.run_main(central))
        report = self.report()
        self.assertEqual("1.0.0-RC1", report["baseline"])
        self.assertEqual([], report["incompatible"])
        self.assertEqual([{"element": "key:c", "change": "removed", "before": "type=int", "after": None,
                           "reason": "renamed b, forRemoval since 1.0 (#9)", "date": "2027-02-01"}],
                         report["excluded"])

    def test_the_command_line_overrides_the_flag(self):
        central = {METADATA: metadata("0.5.0"), inventory_url("0.5.0"): inventory("key|c|type=int").encode()}
        self.assertEqual(1, self.run_main(central, "--fail-on-incompatible", "true"))

    def test_a_refused_exclusion_line_stops_the_comparison_in_report_mode_too(self):
        (self.root / "api-inventory-excludes.txt").write_text("key:c | | 2027-02-01\n", encoding="utf-8")
        self.assertEqual(2, self.run_main({METADATA: metadata("0.5.0")}))
        self.assertIn("key:c has no reason", self.out.getvalue())

    def test_no_current_inventory_stops_it(self):
        (self.root / "target" / "api-inventory.txt").unlink()
        self.assertEqual(2, self.run_main({METADATA: metadata("0.5.0")}))
        self.assertIn("-P api-inventory", self.out.getvalue())

    def test_a_baseline_file_on_the_command_line(self):
        old = self.root / "old.txt"
        old.write_text(inventory("key|a|type=int", "key|b|type=int"), encoding="utf-8")
        self.assertEqual(0, self.run_main({}, "--baseline-file", str(old)))
        self.assertEqual("compared", self.report()["status"])
        self.assertEqual([], self.report()["incompatible"])


class TouchesTest(unittest.TestCase):

    def test_what_can_change_the_inventory(self):
        for path in ["pom.xml", "vidocq-runtime/vidocq-runtime-bom/pom.xml", "api-inventory-excludes.txt",
                     "vidocq-runtime/vidocq-runtime-core/src/main/resources/META-INF/vidocq/config-user-keys.properties",
                     "vidocq-runtime/vidocq-runtime-maven-plugin/src/main/resources/META-INF/maven/plugin.xml",
                     "vidocq-runtime/vidocq-runtime-tooling/src/main/java/io/vidocq/runtime/tooling/ApiInventory.java",
                     "vidocq-runtime/vidocq-runtime-config-keys/src/main/java/X.java",
                     "vidocq-parent/vidocq-build-info-maven-plugin/src/main/java/io/vidocq/buildinfo/X.java",
                     ".forgejo/scripts/api-inventory-compare.py", ".forgejo/workflows/pr.yml", ".mvn/maven.config"]:
            with self.subTest(path=path):
                self.assertTrue(compare.touches([path]))

    def test_what_cannot(self):
        self.assertFalse(compare.touches([
            "vidocq-components/vidocq-components-transport/chappe/chappe-http/src/main/java/X.java",
            "vidocq-runtime/docs/api-inventory-design.md", "BUG.md", ".forgejo/scripts/liberty-its.py"]))
        self.assertFalse(compare.touches([]))

    def test_a_large_change_set_does_not_break_the_pipe(self):
        # pr.yml pipes `git diff --name-only` into --touches under `set -o pipefail`. A change set of a few thousand
        # paths (#1480: 8,620, 1.4 MB) outgrows the pipe buffer: if the script answers at the first touching path and
        # leaves, the writer gets SIGPIPE, the pipeline exits 141 and the producer job fails after a green build.
        writer = "import sys\nprint('pom.xml')\nfor i in range(100000):\n    print('a/f%d.java' % i)\n"
        pipeline = "set -o pipefail; %s -c %s | %s -I -B %s --touches" % (
            shlex.quote(sys.executable), shlex.quote(writer), shlex.quote(sys.executable),
            shlex.quote(str(HERE / "api-inventory-compare.py")))
        run = subprocess.run(["bash", "-c", pipeline], capture_output=True, text=True, timeout=60)
        self.assertEqual((0, "touches=true\n"), (run.returncode, run.stdout), run.stderr)


if __name__ == "__main__":
    unittest.main()
