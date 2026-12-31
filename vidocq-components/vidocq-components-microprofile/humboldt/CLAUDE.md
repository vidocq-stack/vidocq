# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Prerequisites

- **Java 25** + **Maven 3.10.0** (`.sdkmanrc` provided — use `sdk env`)
- The official TCK artifacts are on **public Maven Central** (no manual install needed):
  `microprofile-telemetry-tracing-tck:2.2`, `microprofile-telemetry-metrics-tck:2.2`, `microprofile-telemetry-logs-tck:2.2`
- **TCK status: 85/85 PASS on TCK 2.2 (2026-12-01; 2.2-RC3: 85/85 on 2026-10-04; 2.1: 85/85 on 2026-06-24)** — see [`TCK.md`](TCK.md)

## Essential commands

```bash
# Build the reactor (without tests)
./mvnw -ntp install -DskipTests

# Build with unit tests
./mvnw -ntp verify

# Build a single module
./mvnw -ntp -pl humboldt-api install

# TCK — smoke test / full suite / targeted test
./run-official-tck-telemetry-2.2.sh         # smoke
./run-official-tck-telemetry-2.2.sh all     # full suite (85 tests)

# TCK — direct reactor invocation (humboldt-tck is gated by the `tck` profile)
./mvnw -Ptck,tck-smoke -pl humboldt-tck test        # smoke
./mvnw -Ptck,tck-official -pl humboldt-tck test     # full suite
```

> `humboldt-tck` is **in-reactor, gated behind the `tck` Maven profile** (TCK harmonisation —
> same pattern as the `vidocq-runtime-tck-*` runners and the dirac pilot): a plain
> `mvn install` neither downloads nor runs anything TCK-related. The historical
> out-of-reactor constraint (ShrinkWrap Maven Resolver 3.3 vs Model 4.1.0) disappeared
> with the Maven 3.9.16 / Model 4.0.0 migration. See `ROADMAP.md` (M7, decision 2026-07-15).

## Architecture

Humboldt is a MicroProfile Telemetry 2.2 implementation (tracing + metrics + logs, OpenTelemetry 1.67) based on the public OpenTelemetry API, **without bundling `opentelemetry-sdk` or third-party exporters** — the entire SDK is rewritten behind the standard OTel API surface.

```
humboldt-api                       ← public facade + stable SPI (M0)
humboldt-sdk-common                ← Resource, Clock, Attributes, IdGenerator (M1)
humboldt-context                   ← Virtual-Threads-friendly ContextStorage (ThreadLocal; ScopedValue postponed to M8) (M1)
humboldt-sdk-trace                 ← SdkTracerProvider, SpanProcessor, samplers, BatchSpanProcessor VT (M2)
humboldt-exporter-otlp-http        ← OTLP/HTTP exporter (protobuf, JSON) via java.net.http.HttpClient (M3; chappe-client = M3b)
humboldt-exporter-otlp-grpc        ← OTLP/gRPC exporter on Chappe's chappe-grpc-client (opt-in, Vidocq/vidocq#837)
humboldt-propagator-w3c            ← W3C TraceContext + Baggage (M3)
humboldt-sdk-metric                ← Counter/Histogram/UpDownCounter/Gauge, PeriodicReader (M4)
humboldt-sdk-log                   ← LogRecordProcessor, JUL/SLF4J bridge (M5)
humboldt-cdi                       ← @WithSpan interceptor via Vauban (M6)
humboldt-rest                      ← JAX-RS filter via Cassini (M6)
humboldt-runtime                   ← autoconfig aggregator (M6)
humboldt-tck                       ← official TCK runner, in-reactor behind the `tck` Maven profile (M7)
```

**Flow of an instrumented incoming HTTP request**:
`Chappe Filter → humboldt-rest (Cassini) → humboldt-context (HumboldtContextStorage) → @WithSpan resource method → humboldt-sdk-trace → humboldt-exporter-otlp-http → java.net.http.HttpClient → Collector`

**Key architectural decisions** (see `PLAN.md`):

- **OTel API accepted as a dependency** (`opentelemetry-api`, `opentelemetry-context`, `opentelemetry-semconv`). SDK and third-party exporters **rejected**.
- **OTLP/gRPC** via `humboldt-exporter-otlp-grpc` on Chappe's `chappe-grpc-client` (Vidocq/vidocq#837) — never via grpc-java/Netty. It is an opt-in jar: `humboldt-runtime` reads it `requires static` / `provided`, the Vidocq Telemetry extension brings it.
- **English-only documentation** under `docs/en/` (vidocq-docs ADR 0004).
- **Static codegen** (Class-File API JEP 484 + APT) rather than runtime reflection or bytecode agents.

## Architectural constraints not to break

1. **No `import io.opentelemetry.sdk.*`** in humboldt — this code is rewritten, not consumed.
2. **No Netty / grpc-java / OkHttp / Guava dependency** — any exception must go through the `dependency-gatekeeper` agent.
3. **`@WithSpan` must work on virtual threads without pinning** — the context lives in `HumboldtContextStorage` (the one documented `ThreadLocal`, which no longer pins a virtual thread since JDK 21; a move to `ScopedValue`, JEP 506, is postponed to M8); no other `ThreadLocal` (`humboldt-architecture-tests`).
4. **`humboldt-tck` stays gated behind the `tck` Maven profile** — a plain `mvn install` must never download or run anything TCK-related.
5. **MicroProfile Telemetry 2.2 conformance**: any patch to the core must preserve the TCK score once achieved.

## Conventions

- **Explicit Java modules**: all modules have a minimal `module-info.java` with targeted `exports`.
- **Packages**: `io.vidocq.microprofile.humboldt.spi.*` = stable public SPI; `io.vidocq.microprofile.humboldt.internal.*` = internal code.
- **Maven groupId**: `io.vidocq.microprofile.humboldt`.
- **Logging**: `System.getLogger(Class.class.getName())` exclusively, never SLF4J/Log4j in humboldt code itself (humboldt provides a *bridge* to SLF4J, it does not consume it).
- **TDD**: test (or TCK scenario) before the code. See `tasks/todo.md` for M0..M9 breakdown.

## Roadmap

The detailed plan is in `PLAN.md` (§13 milestones M0..M9). In summary:

- **M0** — Java Modules skeleton + workflows + documentation (in progress)
- **M1** — `humboldt-sdk-common` + `humboldt-context` (Resource, Clock, `HumboldtContextStorage`)
- **M2** — `humboldt-sdk-trace` (first complete signal, partial tracing TCK)
- **M3** — `humboldt-propagator-w3c` + `humboldt-exporter-otlp-http` (tracing TCK PASS)
- **M4** — `humboldt-sdk-metric` (metrics TCK PASS)
- **M5** — `humboldt-sdk-log` (logs TCK PASS)
- **M6** — `humboldt-cdi` + `humboldt-rest` + `humboldt-runtime` (`@WithSpan`, auto-instrumentation)
- **M7** ✅ — `humboldt-tck` (in-reactor behind the `tck` Maven profile since 2026-07-15), **TCK 85/85 PASS**
- **M8** — benchmarks vs SmallRye, perf ADRs
- **M9** — complete Antora documentation, release 1.0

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

- The architecture rules (module dependencies, layers, no reflection outside the documented fallbacks, no platform thread, no `ThreadLocal` except the documented one of `HumboldtContextStorage`) are ArchUnit tests in `humboldt-architecture-tests`, built on the shared `vidocq-archrules` library of `vidocq-parent` (test scope; Vidocq/vidocq#289). A new reflective path is documented in `internals.adoc` and added to the rule's fallback list with its reason, never silently.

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
