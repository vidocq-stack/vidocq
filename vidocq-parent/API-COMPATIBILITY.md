# API compatibility gate (japicmp)

The 1.x promise (Vidocq/vidocq#288): the public APIs, the extension SPI, the configuration keys and the Maven plugin
goals stay compatible within 1.x. This page is the gate on the Java part of it: what it compares, how to make it fail
the build at 1.0.0-RC1, and how to let a change through. The configuration keys and the plugin parameters are another
design, `vidocq-runtime/docs/api-inventory-design.md`: their inventory, `api-inventory.txt`, is written by the
`api-inventory` goal of `vidocq-build-info-maven-plugin` on the build root (below), and compared with the one of the
baseline in pull requests ([below](#the-inventory-in-pull-requests)), under the same flag as japicmp.

## The api-inventory goal

Bound on the build root only, by its `release` profile (the file is attached to `io.vidocq:vidocq-build`,
classifier `api-inventory`, type `txt`, signed and published with the aggregate SBOM) and by its `api-inventory`
profile (`./mvnw -P api-inventory,'!incubator' -pl . -am package -DskipTests`). It writes
`target/api-inventory.txt` with the tool `vidocq-api-inventory` of `vidocq-runtime-tooling`, which the root gives the
plugin as a dependency. No third-party dependency: the plugin stays plain JDK code.

| Parameter | Default | Meaning |
|---|---|---|
| `outputFile` | `${project.build.directory}/api-inventory.txt` | The file written |
| `attach` (`vidocq.api-inventory.attach`) | `true` | Attach the file to the project |
| `skip` (`vidocq.api-inventory.skip`) | `false` | Write nothing |
| `bom` | `io.vidocq.runtime:vidocq-runtime-bom` | The BOM whose managed modules are the published jars |

Every published plugin has its descriptor written by hand, in its sources: one without stops the goal.

## The inventory in pull requests

A pull request that can change the inventory (a `pom.xml`, a `config-user-keys.properties`, a plugin descriptor, the
generator, `api-inventory-excludes.txt`) regenerates it in the `producer` job of `pr.yml` and compares it with the one
of the baseline, the version this gate compares with (`japicmp.baseline`, else the latest release), fetched from
Maven Central: `.forgejo/scripts/api-inventory-compare.py`. It writes `target/api-inventory/compatibility.json` in the
build root, and the Sonar analysis adds its incompatible changes to the same pull-request comment. Every release
before 1.0.0-RC1 has no inventory: until then the comparison says "no inventory in <version>: nothing to compare".

- **Mode**: `japicmp.fail-on-incompatible`, one flag for the Java API and the inventory. `true` fails the job, after
  the comment, on an incompatible change of a key or a parameter (a key removed or renamed, a type narrowed, a value
  or a default changed, a parameter removed or made required, its user property renamed; the full table is in
  `vidocq-runtime/docs/api-inventory-design.md`).
- **Letting a change through**: `api-inventory-excludes.txt` at the root of the monorepo, the format of
  `japicmp-excludes.txt` and its refusals, with an element `key:<name>`, `goal:<groupId>:<artifactId>:<goal>` or
  `goal:<groupId>:<artifactId>:<goal>#<parameter>`:

  ```
  # element | reason | date (yyyy-MM-dd)
  key:vidocq.dev.port | renamed vidocq.devconsole.port, deprecated forRemoval since 1.2.0 (#1234), 2.0 | 2027-03-01
  ```
- **Locally**: `./mvnw -P api-inventory,'!incubator' -pl . -am package -DskipTests`, then
  `python3 .forgejo/scripts/api-inventory-compare.py` (or `--baseline-file <an older api-inventory.txt>`).

## What it does

`vidocq-parent` configures [japicmp](https://siom79.github.io/japicmp/) 0.26.3 in its `quality` profile (the profile the
CI builds with). In each module it compares the jar just built with a released version of the same artifact from
Maven Central, and writes `target/japicmp/api-compatibility.{xml,md,html}`. The Sonar analysis of the CI
(`Vidocq/ci`, `sonar-analysis`) turns the XML into one pull-request comment, "API compatibility with the last release
(japicmp)".

**Today it reports and never fails.** One property switches it to failing mode.

### What is compared

The `api-scope` goal of `vidocq-build-info-maven-plugin` (bound at `process-classes` in every module that has
`src/main`) works it out from the module itself, so that no module lists its packages by hand:

| Module | Compared |
|---|---|
| a published module (`maven.deploy.skip` is not `true`, in its pom or a parent) | yes, the packages its `module-info.class` exports to every module |
| a package exported `to` named modules only | no: not API |
| a package with a segment `internal` (`io.vidocq.foo.internal`), exported to every module or not | no: the `.internal` convention |
| a module that exports nothing to every module (the `chappe-http` transport, most annotation processors and runtime extensions) | no, nothing to compare |
| a module that is never released (`maven.deploy.skip=true`: tests, examples, benchmarks, integration tests) | no |
| the artifacts of `japicmp.out-of-scope`: `vauban-core` (the extension SPI names no type of the container, #1175; `vauban-api` stays in), `vidocq-runtime-h2-repackaged` (H2's own API) | no |
| a module with no earlier release (new, or renamed: the Chappe protocol modules and the repackaged H2 of 0.6.0) | nothing to compare with (`ignoreMissingOldVersion`) |

japicmp's filter for a package takes the packages below it (`a.b` names `a.b.c`), so the goal also excludes, below an API
package, every package of the module that is not API, and every package named `internal`, in the release too.

The log of each module says which packages were compared (`API scope: 2 exported packages compared: …`) or why none.

A class of the old release that names a type absent from the class path of the comparison (a `jakarta.*`,
`javax.*` or `org.eclipse.microprofile.*` type a brick leaves `provided`, and the protocol types Chappe moved out of
`chappe-api` in 0.6.0, #685) is loaded without failing: the parent and the Chappe parent list them in
`ignoreMissingClassesByRegularExpressions`.

## The properties

All in `vidocq-parent/pom.xml`, overridable with `-D` on the command line.

| Property | Default | Meaning |
|---|---|---|
| `japicmp.fail-on-incompatible` | `false` | `false`: report mode. `true`: failing mode, for every module: a binary or a source incompatibility in an exported package fails the build; and an incompatible change of the API inventory fails the pull request |
| `japicmp.baseline` | empty | The version to compare with, for the API inventory too. Empty: the latest release `x.y.Z` on Central (a release candidate is not one). `1.0.0-RC1`: that version |
| `japicmp.skip` | `${maven.deploy.skip}` | `true` turns the comparison off for a module. The `api-scope` goal sets it for the modules above |
| `japicmp.out-of-scope` | `vauban-core,vidocq-runtime-h2-repackaged` | The artifactIds outside the promise, separated by commas |
| `japicmp.version` | `0.26.3` | The plugin |

## Flipping it at 1.0.0-RC1

The first baseline is 1.0.0-RC1: the RC1 release is the first jar every later build is compared with. After that tag
exists on Central, in one pull request on `main`:

1. In `vidocq-parent/pom.xml`, set `<japicmp.baseline>1.0.0-RC1</japicmp.baseline>` (while no `1.0.0` exists: the latest
   `x.y.Z` release would still be 0.x, and a release candidate never matches it).
2. In the same file, set `<japicmp.fail-on-incompatible>true</japicmp.fail-on-incompatible>`.
3. Check the whole reactor, as the CI does, and read the comment:
   `./mvnw -Dgib.disable=true -P '!incubator' -Pquality verify -DskipTests`.
4. In the same file, remove from `ignoreMissingClassesByRegularExpressions` the two patterns of the names up to 0.5
   (#1477): no baseline mentions them any more.
5. Title of the pull request: `[PARENT] build(parent): the API compatibility gate fails the build (#288)`.

Released 1.0.0: empty `japicmp.baseline` again, the latest release is 1.0.0. A patch release line
(`maintenance/1.0`) builds against the latest release of the line, the same way.

A repository outside the monorepo (`erasmus`, `tassis`, `verne`) inherits the parent: its first build against a
parent with the flag on fails if its own API changed since its last release. It pins
`<japicmp.fail-on-incompatible>false</japicmp.fail-on-incompatible>` in its root pom until it is ready, or sets
`japicmp.skip`.

### What a red build looks like

The `japicmp:cmp` goal fails on the module, naming every incompatible element and the kind of change:

```
[ERROR] Failed to execute goal com.github.siom79.japicmp:japicmp-maven-plugin:0.26.3:cmp (api-compatibility)
  on project vidocq-runtime-migration-extension: There is at least one incompatibility:
  io.vidocq.runtime.extensions.essentials.migration.MigrationExtension.beforeStart(io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder):METHOD_REMOVED,
  io.vidocq.runtime.extensions.essentials.migration.MigrationExtension.configure(io.vidocq.runtime.spi.VidocqConfiguration):METHOD_REMOVED
```

`target/japicmp/api-compatibility.md` in that module reads better, and the pull-request comment has the same list.
Every module that the failing one has downstream is skipped by the reactor, as with any failure.

## Letting a change through

An incompatible change is allowed in 1.x for one of two reasons, nothing else.

1. **Deprecated for removal first.** A public element that goes away or changes incompatibly is first marked
   `@Deprecated(since = "1.y", forRemoval = true)` in a 1.x release, with its replacement in the Javadoc, and stays
   until 2.0. Marking it is a compatible change: the gate stays green. Removing it is a 2.0 change: the baseline of the
   2.0 line is the last 1.x release, and the removal of each such element is listed in the exclusion file below,
   with `forRemoval since 1.y` in the reason. japicmp matches an annotation by name, not by its `forRemoval` value,
   so the gate cannot check that the deprecation was `forRemoval`: the reviewer does, against the baseline's Javadoc.
2. **A reviewed exclusion.** The module's `japicmp-excludes.txt`, next to its `pom.xml`, one line per element:

   ```
   # element | reason | date (yyyy-MM-dd)
   io.vidocq.jakartaee.foy.spi.cdi.BeanProvider | removed: forRemoval since 1.2.0 (#1234), 2.0 | 2027-03-01
   io.vidocq.jakartaee.foy.spi.session.SessionStore#legacy(java.lang.String) | package-private since 1.3.0, never documented (#1301) | 2027-03-02
   ```

   - The element is what japicmp's `<exclude>` reads: `pkg.Class` (the class and its nested types), `pkg.Class$Nested`
     (one nested type), `pkg.Class#method(java.lang.String,int)` (the arguments separated by a comma, no space),
     `pkg.Class#FIELD`, or `pkg.component.*` (a package). The red build prints `pkg.Class.method(args):METHOD_REMOVED`:
     the entry is `pkg.Class#method(args)`.
   - The reason is mandatory and names the ticket. The date is when the maintainers agreed.
   - A line without a reason or with a bad date, an annotation filter (`@…`) and a wildcard over a whole component
     (`io.vidocq.*`) are refused: the build stops at `api-scope`, naming the line.
   - The file is in the diff of the pull request that makes the change, so that the review sees what is let through
     and why. An entry stays as long as the incompatibility is in the baseline; a new baseline (1.0.0) clears them.
   - Added elements are never a problem: japicmp compares what the baseline had.

The packages that are not API are not compared at all, so nothing is listed for them: name a package `….internal`, or
export it `to` the modules that need it.
