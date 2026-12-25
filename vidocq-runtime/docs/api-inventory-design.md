# Inventory of configuration keys and plugin parameters (design)

Part of the 1.x compatibility promise (Vidocq/vidocq#288): "public APIs, configuration keys, extension SPI and Maven
plugin goals stay compatible within 1.x". The Java part of it, the packages a module exports, is checked by japicmp
(`vidocq-parent/API-COMPATIBILITY.md`). What japicmp cannot see is the two surfaces below. This note is the design of
their check, built in three steps: the inventory, the comparison in `pr.yml`, and its section in the pull-request
comment of `Vidocq/ci` (all three implemented, see [What is implemented](#what-is-implemented)).

## What is compared

| Surface | Where it is known today | A compatible change | An incompatible change |
|---|---|---|---|
| Configuration key (`vidocq.*` and the keys of the bricks) | `META-INF/vidocq/config-user-keys.properties` of the jar that reads it (written by hand, format 1: `key\|attribute=value`), read by `vidocq-runtime-config-keys` (`KeyFiles`, `KeyCatalog`); `VidocqExtension.configKeys()`, which the check at start goes by | a key added; a `doc` changed; a `values` entry added; a default added where there was none | a key removed or renamed; a `type` narrowed (`string` to `boolean`, `int` to `boolean`); a `values` entry removed; a `default` changed; a key that had a default and now has none |
| Plugin goal and parameter | the hand-written `vidocq-runtime/vidocq-runtime-maven-plugin/src/main/resources/META-INF/maven/plugin.xml` (a `<parameter>` per parameter with its type and `required`, and in `<configuration>` its default and its user property), which the `PluginDescriptor*Test` classes check against the mojos; the descriptors of `vidocq-build-info-maven-plugin` and of the other plugins of the monorepo have the same shape | a goal added; a parameter added with a default or not required; a `required` parameter made optional | a goal removed or renamed; a parameter removed or renamed; the user property (`${vidocq.…}`) of a parameter renamed or removed; a `type` changed; a parameter made required; a `default-value` changed |

A key a jar reads but does not describe is not in the inventory: the inventory is as complete as the description
files are, and `ConfigKeyDescriptionFilesTest` already keeps them whole for the runtime modules. The MicroProfile
Config keys (`mp.*`, `@ConfigProperty`) join the inventory when `config-keys.properties` is generated (the reference
page says nothing generates it yet).

## The inventory

One text file per release, `api-inventory.txt`, sorted and without a date, so that two builds of a commit write the
same bytes. One line per fact, the same shape as the description files:

```
format=1
key|vidocq.devconsole.port|type=int|default=8888
key|vidocq.launch.mode|values=auto,dev,test,prod|default=auto
goal|io.vidocq.runtime:vidocq-runtime-maven-plugin:dev|param=debounceMillis|type=long|required=false|property=vidocq.dev.debounceMillis|default=250
```

A generator in `vidocq-runtime-tooling` (it already depends on `vidocq-runtime-config-keys` alone) walks the jars of
the release bill of materials (`vidocq-runtime-bom`, the same list `patch-plan.py` calls published) and the plugin
descriptors, and writes the file. It runs in the build root, next to the aggregate SBOM, and the release attaches the
file to `io.vidocq:vidocq-build` (classifier `api-inventory`, type `txt`), so that Central holds one inventory per
release.

## What is implemented

The inventory, as above, with these precisions (Vidocq/vidocq#288, step 1):

- **The writer** is `ApiInventory` in `vidocq-runtime-tooling`, which reads the key descriptions through `KeyFiles` and
  `KeyCatalog`, and the descriptors with the JDK's XML parser (no DTD, no external entity). It is the
  `java.util.spi.ToolProvider` named `vidocq-api-inventory`: `--output <file> [--keys <jar or directory>]...
  [--plugin <jar, directory or plugin.xml>]...`. A description with a problem, or a descriptor that cannot be read,
  fails it and no file is written: an inventory with a gap would freeze less than it says.
- **The lines.** A key gives, in this order, `type`, `values`, `default`, `required`, `when`, `ref`, `deprecated`, as
  its description writes them (no `doc`, no `source`). A goal has a line of its own
  (`goal|<groupId>:<artifactId>:<goal>`), so that a goal without a parameter is in the inventory too. A parameter is
  listed when a build can set it (its descriptor does not say `editable=false`): `param`, `type`, `required`, then
  `property` when its configuration is one `${name}`, `expression` as written otherwise, and `default` (its
  `default-value`). A `\`, a `|` and a line break in a value are written `\\`, `\|` and `\n`. The file is UTF-8, one
  line feed after each line.
- **How it runs.** The `api-inventory` goal of `vidocq-build-info-maven-plugin`, on the build root. The plugin cannot
  depend on `vidocq-runtime-tooling`, which is built with it, so the root's `pluginManagement` gives it the tooling as
  a plugin dependency, and the goal finds the tool by name. That dependency makes the reactor build the root after the
  plugin, the tooling, `vidocq-runtime-config-keys` and their parents, still before the bricks. So the goal reads the
  **sources** of the reactor, not its jars: a release stages what the root carries when the root is built. The files
  read are written by hand and copied into the jars as they are, but for `@project.version@`, which the inventory does
  not hold. It reads every project of the reactor, those `-pl` leaves out too (`MavenSession.getAllProjects()`):
  - the `META-INF/vidocq/config-user-keys.properties` of each module `vidocq-runtime-bom` manages, in a resource
    directory without a target path (13 modules today);
  - the `META-INF/maven/plugin.xml` of each module of packaging `maven-plugin` that is deployed (`maven.deploy.skip` is
    not `true`). Four plugins have it written by hand: `vidocq-runtime-maven-plugin`, `vidocq-build-info-maven-plugin`,
    `vauban-maven-plugin`, `mansart-data-maven-plugin`. Five more are published with a descriptor that
    `maven-plugin-plugin` generates at their own build, after the root: `cassini-maven-plugin`,
    `champollion-codegen-maven-plugin`, `champollion-protobuf-maven-plugin`, `chappe-static-index-maven-plugin`,
    `ibarra-maven-plugin`. The root names them in `unreadPlugins`: the goal logs a warning for each and leaves them
    out. A published plugin in neither case stops the goal. Whether they get a hand-written descriptor (and a
    `PluginDescriptor*Test`), or the inventory reads them another way, is open.
- **Where the file lands.** `target/api-inventory.txt` of the build root, next to the aggregate SBOM, attached to
  `io.vidocq:vidocq-build`, classifier `api-inventory`, type `txt`: the `release` profile of the root runs the goal at
  `package`, after `makeAggregateBom`, so that `maven-gpg-plugin` signs it and `central-publishing-maven-plugin`
  publishes it with the SBOM, with no change to `release.yml`. In a patch release (`patch-versions.py`), the root's
  `${project.version}` of the plugin and of the tooling become the line's version, which Central has.
- **Outside a release**, the `api-inventory` profile runs the goal alone:
  `./mvnw -P api-inventory,'!incubator' -pl . -am package -DskipTests` builds what the root needs (the plugin, the
  tooling and what they are built with, sixteen modules) and writes the file. Two runs on one commit write the same bytes.

The comparison and the comment, as [below](#the-comparison), with these precisions (steps 2 and 3):

- **The script** is `.forgejo/scripts/api-inventory-compare.py` (standard library only), with its offline test
  `api-inventory-compare-test.py`, which `pr.yml` runs with the other `*-test.py`. It diffs the baseline's inventory
  with `target/api-inventory.txt` and classifies each change by the table of [What is compared](#what-is-compared).
  What the table leaves open, it decides this way, always on the side of the user who already relies on the fact:
  - a type change is compatible only when every value of the old type is a value of the new one (to `string`, `int`
    to `long` or `double`, `long` to `double`, the same for the elements of a `list:`); a key without `type` is a
    `string`. A parameter's type is a Java class: any change is incompatible;
  - `values` appearing on a key that had none is incompatible (restricted), disappearing is compatible;
  - `required`: made required is incompatible, made optional compatible, for a key as for a parameter;
  - `when` and `ref` added or changed are incompatible, removed compatible (the key accepts more); `deprecated`
    never breaks anything;
  - a parameter's `property` or `expression` changed or removed is incompatible, added compatible; its `default`
    like a key's; a parameter added `required=true` with neither a default nor an expression is incompatible;
  - a goal removed is one change, its parameters go with it; a goal added lists no parameter either;
  - a fact the script does not know (a later format) is compared as written: any change of it is incompatible.
- **The baseline** is the Java gate's: `japicmp.baseline` of `vidocq-parent/pom.xml`, else the highest `x.y.Z` of
  `io.vidocq:vidocq-build` on Maven Central below the version of the build (`maven-metadata.xml`; a release candidate
  is not one, and `x.y.Z-SNAPSHOT` is below `x.y.Z`, so a maintenance line compares with its own last release). Its
  inventory, `vidocq-build-<v>-api-inventory.txt`, is read from `repo1.maven.org` directly, as
  `scan-released-sboms.py` reads the SBOMs, with no Maven resolution. No release has one before 1.0.0-RC1: a
  baseline without an inventory, or no release at all, is a notice ("no inventory in 0.5.0: nothing to compare");
  Central out of reach, after four tries, is a warning. Neither fails.
- **The exceptions**: `api-inventory-excludes.txt` at the root, with its header only. The script refuses what
  `ApiExclusions` refuses (not three fields, no element, no reason, a date that is not `yyyy-MM-dd`), and also an
  element that is not `key:<name>`, `goal:<groupId>:<artifactId>:<goal>` (the goal and all its parameters) or
  `goal:<groupId>:<artifactId>:<goal>#<parameter>`, and any wildcard. A refused line stops the script (exit 2), in
  report mode too, as it stops the Java gate. A line that lets nothing through is a warning.
- **The report** is `target/api-inventory/compatibility.json` of the build root, read by `api-compat-comment.py` of
  `Vidocq/ci`, which adds a section to the japicmp comment (marker `<!-- vidocq-japicmp -->`) instead of a second
  comment: `status` (`compared`, `no-baseline`, `no-baseline-inventory`, `unavailable`), `message`, `version`,
  `baseline`, `failOnIncompatible`, and the lists `incompatible`, `excluded` (with `reason` and `date`), `compatible`
  and `unusedExclusions`. A change is `{"element", "change", "before", "after"}`: the element as the exclusion file
  names it, the change in words (`removed`, `default changed`, `type widened`, ...), the facts or values before and
  after as the inventory writes them.
- **The mode**: `japicmp.fail-on-incompatible` of `vidocq-parent/pom.xml` (`--fail-on-incompatible` overrides it on
  the command line). `false`: exit 0 whatever the changes. `true`: exit 1 on an incompatible change the exclusion file
  does not let through.
- **In `pr.yml`**, the `producer` job, after the build and before the SonarQube analysis: `--touches` reads the
  changed paths and says whether the change set can change the inventory or its comparison (a `pom.xml`, a
  `config-user-keys.properties`, a `META-INF/maven/plugin.xml`, `vidocq-runtime-tooling`, `vidocq-runtime-config-keys`,
  `vidocq-build-info-maven-plugin`, `.mvn/`, the exclusion file, the script and `pr.yml`). Only then the inventory is
  regenerated (`mvn -P 'api-inventory,!incubator' -pl . -am package -DskipTests`, 7 s from a clean tree on a laptop)
  and compared. A docs-only pull request runs neither. In failing mode the job fails in its last step, `API inventory
  gate`, after the analysis has posted the comment. A pull request whose analysis is skipped (no Java module holding
  a changed file, for example one that only edits the exclusion file) gets no comment: the step's log has the
  comparison.

## The comparison

A pull request build (`pr.yml`, the step that already runs the quality profile) regenerates the inventory, fetches
the one of the baseline (`japicmp.baseline`, else the latest release, the property of the Java gate) from Central,
and diffs them with a small script in `.forgejo/scripts/` (Python, with its own test, like `patch-plan.py`). The
output is a report of the changes in the build root's `target/api-inventory/`, a `target/japicmp/`-like folder the
Sonar-analysis action of `Vidocq/ci` reads, so that its pull-request comment gains a second section.

Report mode until 1.0.0-RC1, as for the Java gate, and failing mode with the same property
(`japicmp.fail-on-incompatible`): one flag for the three surfaces.

## Exceptions

The same mechanism as the Java gate, so that a reviewer learns one: `api-inventory-excludes.txt` at the root of the
monorepo, `element | reason | date` per line, where the element is `key:<name>` or `goal:<goal>#<parameter>` (`<goal>`
written `<groupId>:<artifactId>:<goal>`; `goal:<goal>` alone covers the goal and all its parameters). The
`ApiExclusions` reader of `vidocq-build-info-maven-plugin` refuses a line without a reason or a date; the inventory
script reuses its format and its refusals. A key goes through `@Deprecated(forRemoval)` first in the sense of the
description file: a new fact `deprecated=true` and `replaced-by=<key>` in `config-user-keys.properties`, kept for the
whole 1.x line, and the runtime warns at start when an application sets such a key (the startup report already
lists the keys it read).

## Open points

- Whether the keys of the bricks (Ravel, Cassini, …) are described in the brick's jar or in its Vidocq runtime
  extension. The inventory follows the description files wherever they are.
- Keys read by an application's own code are not Vidocq's to freeze: the inventory lists the `vidocq.*` and `mp.*`
  keys of the released jars only.
- A parameter whose expression is computed from another (`${project.build.directory}/…`) is compared as written.
