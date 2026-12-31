# AGENTS.md

Single source of agent instructions for this repository (Codex, Claude Code and any other
coding agent). `CLAUDE.md` only imports this file (`@AGENTS.md`): edit the rules here.

> Giuseppe Peano (1858–1932) gave mathematics a rigorous formal notation — the `∈`
> symbol, the Peano axioms — so that expressions could be written without ambiguity and
> evaluated mechanically. The Peano project implements **Jakarta Expression Language
> 6.0**: it parses `${...}` / `#{...}` into an unambiguous tree and evaluates it.

**Status: P0–P9 implementation baseline complete; certification/release remain separate.**
Read [PLAN.md](PLAN.md) before any change — it is the design of
record (spec scope, codegen doctrine, Java Modules layout, integration points, TCK plan,
milestones P0–P9, open questions). Structural decisions marked "to validate" there need
the maintainer's sign-off first.

## Ecosystem rules

Peano is one repository of the Vidocq ecosystem. These rules are shared by every Vidocq
repository; the summary below is self-contained, the **full text lives in
`vidocq-workspace/AGENTS.md`** (<https://codefloe.com/Vidocq/vidocq-workspace>). In case
of local divergence, the brick-specific sections further down take precedence.

- **Branch + pull request.** `main` is protected: it requires signed commits and green
  `pr-validate` / `governance-checks` checks. Work on a branch, open a PR, never push to
  `main`.
- **Signed and signed-off commits** — `git commit -S -s`: GPG signature (key registered in
  `Vidocq/governance`, CLA signed) and DCO `Signed-off-by` trailer (see `CONTRIBUTING.md`).
- **Conventional Commits in English**, with the project ticket when there is one.
- **AI provenance** — when an AI tool helped, add a `Co-Authored-By: <tool> <email>`
  trailer (e.g. `Co-Authored-By: Claude Opus 4.x <noreply@anthropic.com>`, or the Codex
  equivalent). It is a provenance record, not a claim of co-authorship: author and
  committer stay the human.
- **Mandatory TDD** — test (or TCK scenario) first; red → green → refactor.
- **Java Modules** — strict `module-info.java`, minimal `exports`, no unjustified `opens`,
  no classpath. Say "Java Modules" / "Java module", **never "JPMS"**.
- **Zero runtime dependency beyond the Jakarta API** this brick implements. Build tooling
  may take a dependency when justified in the PR and named in the module's reference page.
- **Static code generation over runtime reflection** — Class-File API (JEP 484) and APT at
  build time; no dynamic proxies, no ASM/Byte Buddy. AOT-compatible.
- **Virtual threads** for I/O; no platform-thread pool without a documented reason.
- **`BUG.md` / `BENCH.md`** — every reproducible bug goes in `BUG.md` (id, date, symptom,
  minimal repro, hypothesised cause, status); every performance figure goes in `BENCH.md`
  (date, hardware/JVM, exact command, raw results, delta vs previous run) before it may
  appear in a README or a commit message.
- **English everywhere** — code, Javadoc, comments, commits, CI, issues/PRs and every
  Markdown file. Exchanges with the maintainer stay in French.
- **Docs** in `docs/en` as an Antora component, English-only (see below).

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

## Prerequisites

- **Java 25** + **Maven 3.10.0** (`.sdkmanrc` provided — use `sdk env`)
- `jakarta.el:jakarta.el-api:6.0.1` is already modular upstream (module `jakarta.el`) —
  no Vidocq fork needed.
- The official EL 6.0.1 TCK is `jakarta.tck:jakarta-expression-language-tck:6.0.1`;
  use the run script to install the distribution and execute it (see PLAN.md "TCK plan").
- The build identity of each jar (`vidocq-build-info-maven-plugin`, from `vidocq-parent`) reads `.git`
  itself: the build goes on outside a repository or before its first commit (Vidocq/vidocq#713).

## Essential Commands

```bash
sdk env
./mvnw -ntp install                               # default reactor (no TCK)
./mvnw test
./mvnw -Ptck -pl peano-tck test                   # test support only, not a TCK pass
./run-official-tck-el-6.0.sh all                  # official full TCK, including signatures
```

`peano-tck` is **in-reactor behind the `tck` Maven profile** from day one: a plain
`./mvnw install` neither builds nor downloads anything TCK-related.

## Architecture

```
peano-core   ← Engine: parser, AST, interpreter, coercions,
               provides jakarta.el.ExpressionFactory
peano-api    ← Application-owned accessor tables, exports io.vidocq.jakartaee.peano.spi
peano-processor ← Build-time APT property tables, module-path processor service
peano-tck    ← Official EL 6.0 TCK runner, in-reactor behind `tck`
peano-compiler ← Build-time Class-File API literal/constant expression compilation
peano-bench  ← Opt-in, non-published modular JMH/Expressly comparison harness
```

## Architecture Constraints Not to Violate

1. **Runtime modules depend on nothing beyond `jakarta.el`** — no CDI, no Pages, no
   Servlet, no third-party parser generator. Peano never depends on Ibarra or Vauban;
   they depend on Peano (or only on the `jakarta.el` API).
2. **No `java.desktop`** — do not use `java.beans` introspection in Peano code; the
   accessor logic (getter/setter/record naming) is Peano's own.
   Approved exception (2026-10-11): the opt-in `peano-beans-compat` module alone may
   require `java.desktop` and use the JDK PropertyEditor registry. Installing it enables
   that compatibility path in both reflection modes; other modules remain desktop-free.
3. **The interpreter is the oracle** — every generated accessor table and every compiled
   expression is tested differentially against the interpreter / reflective path.
4. **No bytecode generation at run time** unless PLAN.md open question 1 is decided
   otherwise. Class-File API generation runs at build time.
5. **Reflection only in the documented fallback** (the API's `BeanELResolver` and
   whatever PLAN.md lists); never `setAccessible`, never `opens`.
6. **No `synchronized`, no `ThreadLocal`** — caches are `ConcurrentHashMap`; evaluation
   state travels in the `ELContext`.
7. **JUnit 6** (`junit-bom` managed by `vidocq-parent`), no Mockito — hand-written
   fixtures and doubles only.
8. **Language** — code, Javadoc, comments, commit messages and every `.md` file are in
   **English**.

**Architecture rules as tests** — **ArchUnit** (`com.tngtech.archunit:archunit`, Apache-2.0, through the shared
`vidocq-archrules` library of `vidocq-parent`) is test scope, used only by the test-only module
`peano-architecture-tests` (Vidocq/vidocq#289): its `ArchitectureRules` turn constraints 1, 2, 5 and 6 into tests on the
classes of every module of the default reactor. The documented reflective fallbacks are listed with their reasons in
`ArchitectureRules.REFLECTIVE_FALLBACKS`; never add one without a documented reason there. `peano-beans-compat`
(the `java.desktop` exception) is outside the default reactor and is not covered.

Approved build-tool exception (2026-10-11): peano-processor may also be discovered
on Maven's annotation processor classpath. Its named-module service remains supported;
applications, generated tables and runtime modules continue to use Java Modules only.

## Conventions

- **Maven groupId**: `io.vidocq.jakartaee.peano`; version `0.4.0-SNAPSHOT` (workspace dev line,
  parent `io.vidocq:vidocq-parent:0.4.0-SNAPSHOT`).
- **Packages**: `io.vidocq.jakartaee.peano.core.internal.*` = implementation, not exported to applications;
  the syntax package has only the qualified export to the build-time compiler prescribed in PLAN.md.
  discovery only through `provides jakarta.el.ExpressionFactory`.
- **Records + sealed interfaces** for AST nodes; one test class per grammar production.
- Licence header from `etc/license-header.txt` on every `.java` file.
- Commits: see "Ecosystem rules" above.

## TDD — Test-Driven Development (mandatory)

Red → green → refactor, one spec chapter at a time, following the PLAN.md milestones.
Cite the spec section in commit messages / PR descriptions (e.g. "EL 6.0 §1.23
coercions").

## TCK — Technology Compatibility Kit

EL 6.0.1 passes 361/361 tests on Temurin 25 (2026-10-10). 100 % PASS is a merge gate; any challenge goes
in a `TCK.md` with spec citation — created only if one is actually filed. A pull request runs no TCK:
`ci.tck.command` of the root POM has the `TCK nightly` workflow run `./run-official-tck-el-6.0.sh all` once
a day, on demand on a branch (tag `PEANO`) and for a release. The script installs into a local repository
private to the checkout (`.tck-repository/`, `TCK_LOCAL_REPOSITORY`), never into `~/.m2`.

## AI Principles — Collaboration on This Repository

- **Plan mode by default** on any structural change (new module, new SPI, change to
  the evaluation engine's public shape).
- When the workspace review agents are available (Claude Code subagents in
  `vidocq-workspace/.claude/agents/`), use **`java-modules-guardian`**,
  **`classfile-codegen`**, **`virtual-threads-reviewer`** and **`dependency-gatekeeper`**
  proactively on `module-info.java`, codegen, concurrent code, or `pom.xml` changes.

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
