# Vidocq Module-Info Check

Vidocq is strict about Java Modules: every application is a named module with a hand-curated `module-info.java`.
Some extensions need the **consumer** module to declare a module directive that nothing forces at
compile time — it compiles fine on the classpath and in the TCK, and only breaks on the module path
(a real `docker compose up` / `jlink` boot). The canonical example is schema migration: VDSMLT
scans the `db.migration` package for its SQL scripts, so a
named module must open the folder of its backend (`opens db.migration;` for VDSMLT) or the migration silently
finds nothing at runtime.

The `vidocq-runtime-maven-plugin` catches these at build time.

## The two module-info goals

### `vidocq:check-module-info` — verify (default, fail-fast)

Bound at `process-classes` for every module that uses the Vidocq plugin (inherited from
the `pluginManagement` of `vidocq-runtime-parent` (applications) and `vidocq-runtime-build` (this reactor), alongside `checkpom`). It unions the
*module-info requirements* declared by every resolved dependency (see the descriptor format below)
and checks them against the compiled `module-info.class`. A missing directive fails the build with
the exact, copy-pasteable fix:

```
[ERROR] module-info of 'com.acme.app' is missing 1 directive(s) required by its Vidocq extensions — `vidocq doctor --fix` adds them, or add to src/main/java/module-info.java:
[ERROR]     opens db.migration;   (migration-vdsmlt reads its files there)
```

Configuration:

| Property | Default | Effect |
|---|---|---|
| `vidocq.moduleinfo.skip` | `false` | Skip the check entirely. |
| `vidocq.moduleinfo.failOnMissing` | `true` | `false` downgrades failures to warnings. |

### `vidocq:complete-module-info` — fix (opt-in)

Has **no default phase** — it never runs during a normal build, so it never silently edits
hand-curated source. Invoke it explicitly to add the missing directives for you:

```
mvn vidocq:complete-module-info
```

It rewrites `src/main/java/module-info.java`, inserting the missing `opens` directives before the
module's closing brace (a marked, zero-dependency text insertion). It is **idempotent**: a directive
already present in source is never duplicated.

## Where the requirements come from (for extension authors)

**A first-party extension** states them in its `META-INF/vidocq/extension.properties`, the descriptor the Vidocq CLI
builds its catalog from (Vidocq/vidocq#314). Its `module-info.*` keys are what `vidocq extension add` writes for a
new application, and what `check-module-info` asks of a module that depends on the extension:

```properties
# requires the application declares itself, because the extension does not re-export them (websocket-foy);
# never a module the extension re-exports: Cassini's application requires the extension alone (Vidocq/vidocq#1241)
module-info.requires = jakarta.websocket
# requires static, for the sources the extension's codegen generates (no first-party extension needs one:
# generated sources carry @Generated as a comment, so they need no java.compiler, Vidocq/vidocq#1241)
# module-info.requires.static = <module>
# the resource package the extension reads, opened once it holds a file
module-info.opens-resource-package = db.migration
```

Each backend names its own folder: `migration-vdsmlt` asks for `opens db.migration`. The extension it brings,
`migration`, asks for nothing (Vidocq/vidocq#950: it asked for `opens db.migration` whatever the backend, and an
application that replaced one backend by another failed its build).
No first-party extension ships the file below.

**An extension outside the catalog** declares what its consumers must add by shipping
`src/main/resources/META-INF/vidocq/module-requirements.properties`:

```properties
# requires: comma-separated module names the consumer must read
requires        = some.module, another.module
# opens: comma-separated packages the consumer must open (unqualified)
opens           = com.acme.templates
# opens.to.<module>: a qualified `opens <pkg> to <module>` (rare)
opens.to.io.vidocq.jakartaee.vauban.core = com.acme.app.beans
# reason.<name>: a short why, surfaced in the diagnostic (name = a module or a package)
reason.com.acme.templates = the template engine reads its files there
```

The check unions the requirements of all dependencies, so each lives with the extension that needs it.

## Design notes

**A `requires` applies only to a module that uses the required module.** The check reads the compiled classes, and
asks for `requires jakarta.ws.rs` only when they refer to a package that module exports: a module that depends on
`rest-cassini` only to extend it is not asked for the directives of an application (BUG-20261109-01). When the
classes cannot be read, every `requires` is asked for. A `requires static` does not satisfy a plain `requires`: the
module would be absent at run time (BUG-20261107-03).

**A `requires` an extension re-exports counts for the application (Vidocq/vidocq#1241).** An extension that declares
`requires transitive <api module>` brings that module to every module that requires the extension, so the check reads the
descriptors of the dependency jars and does not ask the application for a `requires` it already reads through the
extension. The chain of `requires transitive` is followed. A `requires static` of the extension does not count for a plain
requirement (the module is absent at run time, BUG-20261107-03), and an `opens` is never inherited.

**An `opens <pkg>` applies only to a module that contains `<pkg>`.** You neither need, nor can
legally, open a package you do not have. The plugin checks the module's output directory for the
package before requiring it, so a module that merely *depends on* an extension (e.g. a library that depends on
`migration-vdsmlt` but ships no `db.migration` folder) is a no-op rather than wrongly told to open a package it
lacks. The folders below an opened package that hold resources are asked for too (`opens db.changelog.changes;`).
This is also what lets the check run reactor-wide.

## What is and is not checked

**Checked:** dependency-driven directives — the `requires` and `opens` an app needs purely because it depends on
an extension. `opens db.migration` of VDSMLT is the marquee case.

**Checked too, from the compiled classes:** the packages the runtime reaches by reflection — the entities (Jakarta
Data) without a model generated at build time, the types a REST resource or provider takes or returns, with the
types their fields and getters hold, and the CDI interceptors with a private method. The goal asks for an `opens` of
each; under `vidocq dev`, the recompile adds them itself.

**Not checked — other reflection on your own classes.** When the app's other DTOs are serialized by JSON-B
(Champollion) *without* static binding, Champollion reflects on them via
`MethodHandles.privateLookupIn`, which requires the app to open the DTO package. This is **not**
caught here, because it depends on the app's own packages and on whether each DTO uses static
binding — knowledge the build-time check cannot derive without false positives. Two ways to avoid the
footgun:

- **Preferred:** annotate the DTO records with `@JsonbStatic` so Champollion generates static
  serializers (zero reflection, no `opens` needed); or
- `opens com.acme.app.dto;` the package(s) containing your JSON-B DTOs.

JAX-RS resource dispatch (Cassini) uses APT-generated adapters with direct typed dispatch, so it does
**not** reflect into your resource packages on the nominal codegen path — no `opens` is needed for it.

## `modularize` moved to the Vauban plugin

**The `vidocq:modularize` goal no longer exists.** It is now `vauban:modularize`, in
`io.vidocq.jakartaee.vauban:vauban-maven-plugin`. Vauban owns the class loader and the module machinery,
so the goal that writes module descriptors belongs there.

Nothing about what it does has changed — same derivation, same `uses` scanning, same split-package
guard, same report. Only the coordinates, the goal prefix, the property names and the output
directory move.

### Migrating a build

```diff
-<plugin>
-    <groupId>io.vidocq</groupId>
-    <artifactId>vidocq-runtime-maven-plugin</artifactId>
-    <executions>
-        <execution>
-            <id>modularize</id>
-            <goals><goal>modularize</goal></goals>
-        </execution>
-    </executions>
-</plugin>
+<plugin>
+    <groupId>io.vidocq.jakartaee.vauban</groupId>
+    <artifactId>vauban-maven-plugin</artifactId>
+    <executions>
+        <execution>
+            <id>modularize</id>
+            <goals><goal>modularize</goal></goals>
+        </execution>
+    </executions>
+</plugin>
```

| Before | After |
|---|---|
| `vidocq:modularize` | `vauban:modularize` |
| `vidocq.modularize.skip` | `vauban.modularize.skip` |
| `vidocq.modularize.mode` | `vauban.modularize.mode` |
| `vidocq.modularize.open` | `vauban.modularize.open` |
| `vidocq.modularize.forceExplicit` | `vauban.modularize.forceExplicit` |
| `target/vidocq-modularized/` | `target/vauban-modularized/` |
| `<release>` | **gone** — every multi-release variant of a jar is analysed, whatever its release, so there was nothing to select |

`vidocq:dev`, `vidocq:jlink` and `vidocq:package` still pick the patched copies up automatically;
they read the new directory. No other change is needed.

The goal's own reference lives with it now, in the Vauban documentation — [`vauban:modularize` in detail](https://codefloe.com/Vidocq/vidocq/src/branch/main/vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/vauban/docs/en/modules/ROOT/pages/reference.adoc).

## Roadmap

- A boot-time diagnostic that turns a runtime `InaccessibleObjectException` into a friendly
  "add `opens X`" message (a targeted net for the JSON-B reflection case above).
- `complete-module-info` scaffolding of a minimal `module-info.java` when none exists.
