# Inventory of configuration keys and plugin parameters (design)

Part of the 1.x compatibility promise (Vidocq/vidocq#288): "public APIs, configuration keys, extension SPI and Maven
plugin goals stay compatible within 1.x". The Java part of it, the packages a module exports, is checked by japicmp
(`vidocq-parent/API-COMPATIBILITY.md`). What japicmp cannot see is the two surfaces below. This note is the design of
their check, to be built in a later pull request; nothing of it is implemented yet.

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

## The comparison

A pull request build (`pr.yml`, the step that already runs the quality profile) regenerates the inventory, fetches
the one of the baseline (`japicmp.baseline`, else the latest release, the property of the Java gate) from Central,
and diffs them with a small script in `.forgejo/scripts/` (Python, with its own test, like `patch-plan.py`). The
output is a table of incompatible changes in the same `target/japicmp/`-like folder the Sonar-analysis action of
`Vidocq/ci` reads, so that its pull-request comment gains a second section; `api-compat-comment.py` needs a reader of
that report, which is a change in `Vidocq/ci`.

Report mode until 1.0.0-RC1, as for the Java gate, and failing mode with the same property
(`japicmp.fail-on-incompatible`): one flag for the three surfaces.

## Exceptions

The same mechanism as the Java gate, so that a reviewer learns one: `api-inventory-excludes.txt` at the root of the
monorepo, `element | reason | date` per line, where the element is `key:<name>` or `goal:<goal>#<parameter>`. The
`ApiExclusions` reader of `vidocq-build-info-maven-plugin` already refuses a line without a reason or a date; the
inventory script reuses its format. A key goes through `@Deprecated(forRemoval)` first in the sense of the
description file: a new fact `deprecated=true` and `replaced-by=<key>` in `config-user-keys.properties`, kept for the
whole 1.x line, and the runtime warns at start when an application sets such a key (the startup report already
lists the keys it read).

## Open points

- Whether the keys of the bricks (Ravel, Cassini, …) are described in the brick's jar or in its Vidocq runtime
  extension. The inventory follows the description files wherever they are.
- Keys read by an application's own code are not Vidocq's to freeze: the inventory lists the `vidocq.*` and `mp.*`
  keys of the released jars only.
- A parameter whose expression is computed from another (`${project.build.directory}/…`) is compared as written.
