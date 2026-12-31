# CLAUDE.md

Contributor guidance for agents working on this repository. See also the companion `AGENTS.md` file.

## Project overview

Vidocq is a **modular Java SE MicroProfile 7.2 runtime** built on **Vauban** (CDI 4.1
Lite). Each MicroProfile/Jakarta spec ships as an independent **extension** discovered via
`ServiceLoader` (Quarkus-inspired). Non-negotiable constraints:

- **JDK 25** with **native Java Modules**: every module has a `module-info.java`.
- **Zero runtime dependencies** in the core; functionality is added through extensions.
- **Virtual-thread native**: use `ScopedValue` (JEP 487) for `@RequestScoped` context — never `ThreadLocal` (pinning).
- **Compile-time over reflection**: Vauban generates proxies/interceptors via the JDK 25 Class-File API; extensions use APT codegen, not runtime reflection (GraalVM-friendly).
- **English only** for code, comments, Javadoc, commits, docs, **and CodeFloe issues/PRs** (title, body, comments) (see `~/.claude/CLAUDE.md`).

## Build, test & run

- Toolchain is pinned in `.sdkmanrc`: **Java 25-tem + Maven 3.10.0**. Run `sdk env install` then `sdk env`.
- Build everything: `mvn clean install` (uses Maven Model 4.0.0; internal module versions are pinned explicitly in root `dependencyManagement`).
- Dev mode (live run of an example/app): `./mvnw vidocq:dev` — reads `vidocq.mainModule` / `vidocq.mainClass` properties (see `vidocq-runtime-examples/vidocq-runtime-mansart-h2-example/pom.xml`).
- Commits must be **DCO signed-off**: `git commit -s` (see `CONTRIBUTING.md`).
- **This repository's own TCK runners are in the reactor**, behind the `tck` profile of
  `vidocq-runtime-integration-tests`: `mvn -Ptck -pl vidocq-runtime-integration-tests/vidocq-runtime-tck-<x> test`.
  They certify the *assembled runtime*. Five of them gate the pull requests (`ci.tck.projects` in the
  root pom, ~45 s): `select-tck` replays only those a change reaches, and all five on any doubt
  (root pom, CI, scripts); `tck-nightly.yml` runs eight. The pull request also runs only the
  tests of the modules a change reaches (`targeted-producer-tests`, every test on any doubt);
  `main` runs the whole suite before publishing. The per-brick runners of the other repositories
  (Servlet 6.1, the official per-spec suites) are a different matter — several stay outside their
  reactor and are launched by their own `run-official-tck-*.sh`.

## Forge & tooling (CodeFloe)

The `vidocq` project (and its org) is hosted on **CodeFloe** (`https://codefloe.com`), a
**Forgejo** instance — not GitHub. Use the **`tea` CLI** (already authenticated, login
`codefloe`, set as default via `tea login list`) to interact with issues, pull requests,
CI/Actions runs, and repo/org config — do **not** use `gh` or GitHub MCP tools for this
repo. Common commands: `tea issues`, `tea pulls`, `tea issues create`, `tea pr create`.

## Architecture & reactor layout

Root reactor modules (`pom.xml`, artifactId `vidocq-runtime-build`: this repository's build, never an
application's parent):

- `vidocq-runtime-bom` — the versions of every published runtime artifact; `ApplicationBomAndParentTest` fails when
  a published module is missing.
- `vidocq-runtime-parent` — the parent of an application (Vidocq/vidocq#339): imports the BOM, wires the indexer and
  the plugin, carries no setting of this repository. Both are published flattened (no parent, no profile).
- `vidocq-runtime-spi` — public extension SPI: `VidocqExtension`, `ExtensionContext`.
- `vidocq-runtime-core` — lifecycle orchestrator, `ServiceLoader` discovery, bean scan.
- `vidocq-runtime-core-codegen` — Vauban indexer APT bundle (wired globally via root `pluginManagement`).
- `vidocq-runtime-extensions/` — delivered extensions, grouped by domain: `*-essentials` (Chappe HTTP), `*-jakartaee-core` (Cassini REST), `*-jakartaee-web` (Mansart data/pool/transactions), `*-microprofile` (config, rest-client, jwt, telemetry, health, metrics, openapi), `*-repackaged` (third-party jars repackaged as Java modules).
- `vidocq-runtime-config-keys` — the one reader of the descriptions of configuration keys a jar ships under `META-INF/vidocq/` (`config-user-keys.properties`, written by the jar's author, and `config-keys.properties`, generated): patterns, problems of a file, merge across jars, the files of a jar (`KeyFiles`) and what a value has against the description of its key (`KeyCatalog.check`). For the runtime and for the tools; no dependency. The format is in `reference.adoc#configuration-key-descriptions`.
- `vidocq-runtime-resource-spi` — the definitions of the resources a deployment declares (`ResourceDefinition`): type, absolute java: name, origin, settings and properties. One file per type, `META-INF/vidocq/resource-definitions/<type>.properties`; used by the pool. Zero dependency.
- `vidocq-runtime-tooling` — project editing shared by the CLI and the plugin (extension catalog, pom and `module-info.java` editors, doctor checks, `vidocq.properties`), `java.xml` and `vidocq-runtime-config-keys` only.
- `vidocq-runtime-maven-plugin`, `vidocq-runtime-cli`, `vidocq-runtime-integration-tests` (Arquillian ITs), `vidocq-runtime-examples`.

## Extension model & codenames

Extensions implement `io.vidocq.runtime.spi.VidocqExtension`, registered via
`provides VidocqExtension with …` in `module-info.java` (or `META-INF/services`). Lifecycle:
`configure` → `beforeStart` (its own beans, through `ContainerCustomizer`) → `onStart` (container ready) →
`onStop` (reverse priority order). `priority()` orders extensions.

An extension whose section of the startup report should be live in the dev console splits that live half —
sampled values, charts, actions — into a companion `-dev` module next to it (`vidocq-runtime-<name>-extension-dev`,
a `LivePanel` service): only `vidocq:dev` ever adds it, and no binary ever contains it (Vidocq/vidocq#143). See
`docs/en/modules/ROOT/pages/dev-console-panels.adoc#dev-module`.

Each extension is named after a **codename** mapping to its spec — keep this mapping when adding modules:

| Codename | Spec / role | Extension artifact |
|---|---|---|
| Chappe | HTTP/1.1+H2+WS+gRPC server | `vidocq-runtime-chappe-webserver-extension` |
| Cassini | JAX-RS 4.0 (transport via Chappe) | `vidocq-runtime-cassini-rest-extension` |
| Ravel | MicroProfile Config 3.1 | `vidocq-runtime-ravel-config-extension` |
| Cyrano | MicroProfile Rest Client 4.0 | `vidocq-runtime-cyrano-rest-client-extension` |
| Cervantes | MicroProfile JWT Auth 2.2 | `vidocq-runtime-cervantes-jwt-extension` |
| Humboldt | MicroProfile Telemetry 2.2 | `vidocq-runtime-humboldt-telemetry-extension` |
| Knock | MicroProfile Health 4.0 | `vidocq-runtime-knock-health-extension` |
| Dirac | MicroProfile Metrics 5.1 | `vidocq-runtime-dirac-metrics-extension` |
| Grimm | MicroProfile OpenAPI 4.2 (+ Swagger UI) | `vidocq-runtime-grimm-openapi-extension` |
| Mansart | Jakarta Data 1.0 / Pool / JTA | `vidocq-runtime-mansart-{data,pool,transactions}-extension` |
| Noether | Jakarta Persistence 3.2 | `vidocq-runtime-noether-persistence-extension` |

### Codegen (APT) wiring — required pattern for apps/examples

**Applications on 0.4.0 or later**: nothing to write. `vidocq create` writes a pom without a parent that declares
`vidocq-runtime-maven-plugin` with `<extensions>true</extensions>` (Vidocq/vidocq#380; `--with-parent` writes
`vidocq-runtime-parent`, which declares the plugin the same way), and its lifecycle participant
(`CodegenPathsParticipant`, declared in `META-INF/plexus/components.xml` — a Sisu index is skipped by Maven 3.9.9 for
Java 25 classes) adds `vidocq-runtime-core-codegen` and each extension's `-codegen` bundle to the compiler's
processor path in the model (Vidocq/vidocq#339), and, without the parent, the rest of the build the parent carried
(`ApplicationBuild`: the executions, `build-info`, the release, the source encoding, the compiler argument, the
lifecycle plugin versions, the Surefire property, the m2e switch; `ApplicationBuildParentAlignmentTest` keeps it equal
to the parent).
`vidocq create` and `vidocq extension add` write no codegen path there; `PomDependencies.codegenWiredByPlugin` is the
test. `vidocq pom convert --to parentless|parent` moves a pom between the two styles.

**Examples of this reactor** inherit `vidocq-runtime-build`, which does not load the plugin as an extension: the
Vauban indexer comes from the root `pluginManagement`, and for **every** `vidocq-runtime-<X>-extension` an example
depends on, add the matching `vidocq-runtime-<X>-extension-codegen` bundle to
`<annotationProcessorPaths combine.children="append">` — the `append` is mandatory so the inherited indexer entry is
preserved. Canonical example: `vidocq-runtime-examples/vidocq-runtime-mansart-h2-example/pom.xml`.

## Maven plugin goals (`vidocq-runtime-maven-plugin`)

`generate` (bean index + codegen), `package` (fat-jar/ZIP distribution), `checkpom`
(wired in `validate` via `pluginManagement`; also warns, never fails, on a dev-only jar declared outside
`test` scope), `module-provides` (`process-classes`: declares in the compiled `module-info.class` the providers
`META-INF/services` lists for the module's own classes, BUG-20261221-52; the one goal m2e runs), `jlink`, `jpackage`,
`docker`, `dev` (also adds the dev console — when the app has
`vidocq-runtime-chappe-webserver-extension` — and each extension's `-dev` companion module, to the child's
module path only, never packaged: Vidocq/vidocq#143), `run` (one forked run, after a forked lifecycle up to
`process-classes`: compiles and indexes first), `test` (continuous testing without the application: the tests
on every change, keys `r`/`f`/`q`), `idea` (experimental, command line only: IntelliJ run configurations in
`.run/`, never `.idea/`; by default, per application, a Maven run of `vidocq:dev` suffixed ` (dev)`, one of `vidocq:run`
suffixed ` (run)`, and a Remote debug one suffixed ` (debug)`; `-Dvidocq.idea.kind=application` writes a single
Application run of the main class instead, with no console; it also writes the shared `.run/Template JUnit.run.xml`
whose VM options name `vidocq-runtime-test-agent` of the plugin's version under `$MAVEN_REPOSITORY$`, resolving that
jar, so IntelliJ starts tests on the module path despite IDEA-391927 — `-Dvidocq.idea.junitTemplate=false` leaves it
out), `vscode` (command line only: `.vscode/` settings
with the Java extension's language server on Java 25 and its automatic build off, tasks for `vidocq:dev`/`run`/`test`, a
debug attach to `vidocq:dev`; a file it did not write is left alone), `eclipse` (command line only: `.eclipse/` launch
configurations, Maven builds of `vidocq:dev`/`run`/`test` and a debug attach to `vidocq:dev`; removes one it no longer
writes, leaves a file it did not write alone). `package`, `jlink`, `jpackage` and `docker` all
drop a dev-only jar even if declared, with a warning. `add-extension` / `remove-extension` (`-Dextensions=…`) make the
edits of `vidocq extension add|remove`: both tools run the same `vidocq-runtime-tooling` code (Vidocq/vidocq#314); `list-extensions` and
`doctor` give the reports of `vidocq extension list` and `vidocq doctor` the same way; `create` (no project needed) writes the
project of `vidocq create`.

**In this repository**, the `vidocq:` prefix does not resolve at the root (`No plugin found for prefix 'vidocq'`): the
root build declares the plugin in `pluginManagement` only, since declaring it in `<build><plugins>` would make a reactor
cycle (`vidocq-runtime-core` is upstream of the plugin), and Maven resolves a prefix from the build's plugins or the
`pluginGroups` of the settings. Either name the plugin (its version comes from `pluginManagement`),
`./mvnw io.vidocq.runtime:vidocq-runtime-maven-plugin:idea`, or add
`<pluginGroups><pluginGroup>io.vidocq.runtime</pluginGroup></pluginGroups>` to `~/.m2/settings.xml` once (an install
of the plugin maps the prefix in the local repository). An application under `vidocq-runtime-parent` declares the
plugin in its build and needs neither.

## Documentation (Antora) conventions

The project documentation lives in `docs/en` as an Antora component and is
aggregated by the **vidocq-docs** site, which provides a **shared UI bundle** (banner,
logo, fonts, colours, footer). **Never customise the documentation UI per project** —
all visual harmonisation is centralised in `vidocq-docs/ui-bundle`.

### Gold reference
**Vauban** is the reference implementation for documentation structure. Mirror its
`docs/en` layout when creating or updating docs. **Chappe** (HTTP server)
and **Vidocq** (runtime orchestrator) are *special cases*, not references: they are not
Jakarta EE / MicroProfile spec implementations.

### Repository layout
- `docs/en/antora.yml` → `name: <project>`, `title:`, versioned per branch (`dev` prerelease on `main`, `'<version>'` on `docs/<version>`), `project-version` attribute, `nav:`, `lang: en`.
- Pages in `modules/ROOT/pages/`, navigation in `modules/ROOT/nav.adoc`, images in
  `modules/ROOT/images/`.
- **English-only** (ADR 0004 in vidocq-docs): no French mirror — do not reintroduce one.

### Canonical navigation (section order)
`index` → `getting-started` → `usage` → `concepts` → `internals` → `tck` →
`performance` → `reference` → `migration`

Multi-module projects (e.g. Vidocq, Mansart) may append `modules/*` / `sub-modules/*`
sub-pages after `migration`.

### TCK / Performance rule (not mutually exclusive)
- Every **spec implementation** — i.e. **all projects except Chappe and Vidocq** — MUST
  have a **`tck`** section documenting TCK coverage/status.
- Projects with a performance story (e.g. **Chappe**) keep their **`performance`** section.
- When **both** sections exist, order them **TCK first, then Performance**.
- **Chappe** and **Vidocq** do not require a `tck` section (not spec implementations).

### `index.adoc` structure
Follow Vauban's `index.adoc`: page title (`= <Project>`), `:description:`, a centred logo
(`image::<project>-logo.png[...,role=module-logo]`), a `[.lead]` paragraph, then
`== Origin of the name`, an `== At a glance` table, and ecosystem / quick-links sections.

### Logo
Provide `modules/ROOT/images/<project>-logo.png` (PNG), referenced from `index.adoc`.

> When you change these documentation rules, keep `AGENTS.md` and `CLAUDE.md` in sync.

## Architecture rules

- The architecture rules (SPI and core dependencies, layers, extensions on the runtime SPI only, no reflection outside the documented fallbacks, no platform thread but the documented ones, no `ThreadLocal`) are ArchUnit tests in `vidocq-runtime-architecture-tests`, built on the shared `vidocq-archrules` library of `vidocq-parent` (test scope; Vidocq/vidocq#289). A new reflective path or platform thread is documented and added to the rule's list with its reason, never silently.
- Every service a runtime module declares in its `module-info.java` is also listed in its `src/main/resources/META-INF/services`: on the class path, where the Arquillian runners and the tests of an application run, a `provides` clause is ignored and the extension is never found. `ClassPathServicesTest` (`vidocq-runtime-architecture-tests`) fails on a `provides` the file does not list (BUG-20261117-10).
- A runtime module that runs `vidocq:generate` as a library, to write the bean list of a jar of another project, sets `<freezeExtensions>false</freezeExtensions>`: a record of frozen extensions belongs to an application, and a jar that carries one makes each application that depends on it run its extensions at every start (BUG-20261118-04). No module of this reactor does it since the langchain4j-cdi MCP extension moved to its own repository (VidocqCodeUniverse_VCU/vidocq_vcu_extension_lc4jcdi), which keeps the setting.

## Build compatible extensions work at build only

A CDI build compatible extension works at build, and only there. `vidocq:generate` runs the extensions of an
application once and records what they did; the packaged application loads that record instead of running them
(Vidocq/vauban#288). An extension that breaks these rules loses work or checks in a packaged application:

- compute from the deployment's classes only: no configuration value, environment variable, outside file or network
  resource in a phase;
- check the start environment in an observer of `jakarta.enterprise.event.Startup` that throws a
  `DeploymentException`, fed with what the build collected (`withParam`); models: Ravel's `ConfigStartCheck`,
  Cervantes' `JwtConfigurationCheck`;
- add annotations, never remove them; carry data in parameters, never in fields of the extension;
- ask `ExtensionPhase.isBuildTime()` only as a last resort, in a class of its own: an extension that asks runs again
  at each start (Heisenberg's `InterceptorPriorityExtension`);
- the brick's Vidocq runtime extension adds its own beans with `ContainerCustomizer.addHostBean`, never
  `addBeanClass`, and its `-codegen` bundle brings the brick's CDI jar to the processor path;
- list in `@io.vidocq.jakartaee.vauban.api.ClientProxies` every interface the extension registers as a synthetic bean of a
  normal scope (`@ApplicationScoped`, `@TransactionScoped`, ...). Vauban generates client proxies at build from the
  classes it compiles, and a synthetic bean has none: the freeze records its descriptor, not a proxy, and a deployment
  that runs its extensions at start has no build step. Without the list, the container builds a
  `java.lang.reflect.Proxy` at every start: every call goes through reflection, the boot is slower, nothing runs ahead
  of time, and every application prints the `RUNTIME CODE GENERATION FALLBACK` warning (Vauban BUG-20261113-19:
  Noether's `EntityManager` and `EntityManagerFactory`). Put it on a class of a module compiled with
  `vauban-processor` that provides its `_VaubanComponents`: the `*-cdi-vauban` extension, or, for a
  container-neutral brick, its Vidocq runtime extension (Vidocq's `NoetherPersistenceExtension`). Public interfaces
  only, no class, no `@Dependent` bean;
- test both ways: the extensions run at start (TCK, another container) and frozen (the startup report says
  `cdi extensions  N extensions frozen at build`, and an invalid environment still stops the start).

Guide: `docs/writing-a-build-compatible-extension.md` in `Vidocq/vidocq-workspace`, and Vauban's concepts page,
"Writing an extension the build can freeze" (`docs/en/modules/ROOT/pages/concepts.adoc#writing-a-frozen-extension`).
