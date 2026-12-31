# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

> Jacob Grimm (1785–1863) devoted his life to cataloguing language — codifying the rules of
> phonetic transformation (Grimm's Law), gathering folk stories, and compiling the
> _Deutsches Wörterbuch_. **Grimm** the project implements **MicroProfile OpenAPI 4.2**: it
> catalogues API contracts, describes every endpoint, and turns running services into living
> documentation.

## Prerequisites

- **Java 25** + **Maven 3.10.0** (`.sdkmanrc` provided — run `sdk env`)
- The official TCK `org.eclipse.microprofile.openapi:microprofile-openapi-tck:4.2` is
  published on Maven Central (as is the 4.1 TCK): Maven resolves it, nothing to install by hand

## Essential Commands

```bash
# Set up SDK environment
sdk env

# Full reactor build (no tests)
./mvnw -ntp install -DskipTests

# Unit tests
./mvnw test

# TCK — smoke test
./run-official-tck-mp-openapi-4.2.sh

# TCK — full suite
./run-official-tck-mp-openapi-4.2.sh all

# TCK — targeted test
./run-official-tck-mp-openapi-4.2.sh -Dtest=ClassName
```

> `grimm-tck` is **outside the reactor** (standalone `pom.xml`, Model 4.0.0, no `<parent>`, no
> `<module>` entry in the root POM, run with `./mvnw -f grimm-tck/pom.xml`) to keep the released
> runtime decoupled from the official TCK. The old ShrinkWrap / Model 4.1.0 reason no longer
> applies (every POM of the workspace is Model 4.0.0). See the workspace `CLAUDE.md` § *TCK
> runners*.

## Architecture

Grimm is a **MicroProfile OpenAPI 4.2** implementation with zero implementation dependencies:
only the MicroProfile OpenAPI API, required Jakarta specs, and the Vidocq modular repackage
`io.vidocq.microprofile.ravel:ravel-mp-config-api` are compiled.

```
grimm-core         ← Scanner, OASFactory impl, model POJOs, JSON/YAML serializer, model merger,
                     spi.gen (OpenApiContribution) + ContributionRegistry (CG-06)
grimm-processor    ← APT processor (CG-06 M1): generates $$GrimmModel companions embedding the
                     per-class OpenAPI fragment as JSON (built with the real grimm-core model
                     objects inside javac) — primary path for the structural JAX-RS subset;
                     the runtime scan is the fallback AND the behavioural oracle of its tests
grimm-cdi-vauban   ← CDI BCE (model built at startup) + /openapi JAX-RS endpoint
grimm-tck          ← TestNG + Arquillian + official MP OpenAPI 4.2 TCK runner (out-of-reactor)
grimm-bench        ← JMH benchmarks vs SmallRye OpenAPI
grimm-examples     ← Standalone and integrated usage examples
```

**Fundamental separation:** `grimm-core` contains all pure Java scanning and serialization logic,
fully independent of CDI. `grimm-cdi-vauban` is the CDI integration layer: a BCE that discovers
annotated beans at startup, orchestrates the model build pipeline, and exposes the result via a
JAX-RS resource class.

**Model build pipeline** (executed once at container startup, result cached):
1. Invoke `OASModelReader` if configured (`mp.openapi.model.reader`) — `ModelReaderInvoker`
2. Read static file (`META-INF/openapi.yaml` / `.json` / `.yml`) — `StaticFileReader`
3. Annotation source: compile-time `$$GrimmModel` fragments first (ContributionRegistry,
   CG-06), then scan of the remaining classes — `AnnotationScanner` (fallback + oracle)
4. Merge all three sources, priority annotations > static file > reader (spec "Processing
   rules") — `ModelMerger`
5. Apply `OASFilter` if configured (`mp.openapi.filter`) — `FilterInvoker`
6. Cache the final `OpenAPI` document — `GrimmModelCache`

**`/openapi` endpoint:** a JAX-RS resource class (`OpenApiResource`) in `grimm-cdi-vauban` that
reads from `GrimmModelCache` and serves the document as `application/json` or `application/yaml`
(content negotiation via `Accept` header; default is YAML per spec §2.2).

## Architecture Constraints — Do Not Violate

1. **Zero implementation imports in `grimm-core`** — only `microprofile-openapi-api`,
   `io.vidocq.microprofile.ravel:ravel-mp-config-api`, `jakarta.ws.rs-api`, `jakarta.annotation-api`.
   No CDI, no Vauban, no Cassini, no Chappe.
2. **No `synchronized` blocks, no `ThreadLocal`** — virtual-thread-friendly.
   Use `ReentrantLock`, `ConcurrentHashMap`, `ScopedValue` where shared state is needed.
3. **No `setAccessible(true)` in production** — use `MethodHandles.privateLookupIn` for
   reflective access; document any `opens` in the `module-info`.
4. **No `java.lang.reflect.Proxy`** — annotation reading via direct reflection or `MethodHandle`;
   no dynamic proxies.
5. **`grimm-tck` stays outside the reactor** (standalone POM, no `<parent>`): the released
   runtime stays decoupled from the official TCK.
6. **TCK 100% PASS is a contract** — any structural change to `grimm-core` or
   `grimm-cdi-vauban` must preserve this score before merge.

## Conventions

- **Explicit Java modules**: every sub-module has a `module-info.java`.
- **Packages**:
  - `io.vidocq.microprofile.grimm.api.*` — public stable SPI (`GrimmConfig`, `GrimmModelCache` interface,
    `ScanConfig`)
  - `io.vidocq.microprofile.grimm.internal.*` — internal code, not exported (scanner, serializer, merger,
    reader)
  - `io.vidocq.microprofile.grimm.cdi.*` — CDI integration (BCE, endpoint, config producer)
- **Maven groupId**: `io.vidocq.microprofile.grimm`
- **Records**: immutable records for configuration (`ScanConfig`, `FilterConfig`, `ServerConfig`)
- **Sealed interfaces**: `ModelSource` sealed interface (`StaticFileSource`, `AnnotationSource`,
  `ReaderSource`) used by `ModelMerger`
- **Pattern matching**: use `switch` on sealed types in `ModelMerger` and `FilterInvoker`
- **Virtual threads**: if any parallel scanning is introduced, use
  `Executors.newVirtualThreadPerTaskExecutor()`
- **Language**: Commit messages, Javadoc, and the content of all `.md` files must be written in **English**.

## TDD Methodology

- **Red → Green → Refactor** — no production code without a prior test.
- Cite the MicroProfile OpenAPI 4.2 spec section in test Javadoc/comments (e.g. `// §2.3.1`).
- Unit tests in the same package as the tested class, named `<Class>Test`.
- No Mockito — manual test doubles (`FakeOASModelReader`, `FakeOASFilter`,
  `FakeConfigSource`, etc.).
- CDI integration tests via Vauban embedded (without Arquillian) in `grimm-cdi-vauban`.
- JMH benchmarks in `grimm-bench` — comparison vs SmallRye OpenAPI from M4+.

## Plan Mode Default

- Enter plan mode for any non-trivial task (adding a scanner phase, modifying `ModelMerger`,
  changing the CDI BCE, touching `module-info.java`).
- Document architecture decisions in `ROADMAP.md` (section "Actioned Decisions").
- Use the `virtual-threads-reviewer` agent for any concurrent code modification.
- Use the `java-modules-guardian` agent after any package addition or `module-info.java` change.

## Available Agents

- `classfile-codegen` — if schema introspection requires compile-time annotation processing
- `virtual-threads-reviewer` — for any concurrent scanning or model caching code
- `java-modules-guardian` — after `module-info.java` modification or new package introduction
- `dependency-gatekeeper` — before any `pom.xml` dependency addition
- `tck-runner` — to diagnose MicroProfile OpenAPI 4.2 TCK failures

## MicroProfile OpenAPI 4.2 TCK

- Framework: **TestNG** (not JUnit — upstream TCK constraint)
- Arquillian container: Vauban embedded + Cassini/Chappe (HTTP transport for `/openapi`)
- TCK artifact: `org.eclipse.microprofile.openapi:microprofile-openapi-tck:4.2`
- Test discovery: the `tck-official` profile of `grimm-tck/pom.xml` scans the official TCK jar
  (`dependenciesToScan`); there is no suite file
- Target score: **100% PASS**
- Excluded tests (if any) documented in `TCK.md` with justification

## Allowed Spec Dependencies

```
org.eclipse.microprofile.openapi:microprofile-openapi-api:4.2
jakarta.ws.rs:jakarta.ws.rs-api:4.0                            (provided)
jakarta.enterprise:jakarta.enterprise.cdi-api:4.1              (provided)
jakarta.annotation:jakarta.annotation-api:3.0                   (provided)
io.vidocq.microprofile.ravel:ravel-mp-config-api:0.4.0-SNAPSHOT              (provided)
org.junit:junit-bom:6.0.3                                       (test, BOM)
```

Any new `<scope>compile</scope>` or `<scope>runtime</scope>` dependency must pass
`dependency-gatekeeper` and be explicitly justified in the PR.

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

## Terminology

Use **Java Modules** (or **Java module** for a single module) when referring to
the Java Platform Module System. Do **not** use the abbreviation **JPMS** — in
prose, identifiers, or documentation.

**"Module" means a Java module, and only that** (#764). In identifiers, keep
`module` where the code deals with Java modules (descriptors, the module path,
layers, `module-info` generation), as in `*-module-it` / `…moduleit`. A Maven
module is a *project* (`subproject` in Maven 4 terms), never `module`. In prose,
say "Java module" when the context does not make it obvious. Full rule: the
Terminology section of the workspace `AGENTS.md`.

## Architecture rules

- The architecture rules (module dependencies, layers, no reflection outside the documented fallbacks, no platform thread, no `ThreadLocal`) are ArchUnit tests in `grimm-architecture-tests`, built on the shared `vidocq-archrules` library of `vidocq-parent` (test scope; Vidocq/vidocq#289). A new reflective path is documented in `internals.adoc` and added to the rule's fallback list with its reason, never silently.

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
- the brick's Vidocq runtime extension adds its own beans with `VaubanContainerBuilder.addHostBean`, never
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
