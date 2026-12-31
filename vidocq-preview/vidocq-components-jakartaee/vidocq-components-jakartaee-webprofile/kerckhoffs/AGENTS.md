# AGENTS.md

Single source of agent instructions for this repository (Codex, Claude Code and any other
coding agent). `CLAUDE.md` only imports this file (`@AGENTS.md`): edit the rules here.

> Auguste Kerckhoffs (1835–1903) formulated in 1883 the principle that a cryptographic
> system must remain secure even if everything about it, except the key, is public. The
> Kerckhoffs project implements **Jakarta Security 4.0**: authentication mechanisms,
> identity stores and the security context of a Jakarta EE application, built in the open
> and generated at build time, with only the credentials left secret.

**Status: preview, K0 to K3 merged.** Identity stores and the `IdentityStoreHandler`, the
built-in BASIC, FORM and custom FORM mechanisms and an application's own mechanism, the built-in
`Pbkdf2PasswordHash`, `@AutoApplySession`,
`@RememberMe`, `SecurityContext.authenticate`, `*Expression` attributes through Jakarta Expression
Language, a minimal Jakarta Authentication (Servlet Container Profile) and Jakarta Authorization (a
`Policy` decides the access to web resources) run on Foy and on the assembled Vidocq runtime. Not
done yet: the database and LDAP identity stores (K4), the OpenID Connect
mechanism (K5: only the ID-token validation, `core.internal.openid`, exists), the mechanism
decorator (needs CDI Full in Vauban) and the Open Liberty WAR (K6). Read
[PLAN.md](PLAN.md) before any change: it is the design of record (spec scope, the
Authentication/Authorization modules of §3 (dependencies one-way, Kerckhoffs → Foy, never the reverse), Java Modules layout, security rules, TCK plan,
milestones K0–K7, open questions). Structural decisions marked "to validate" there need the
maintainer's sign-off first.

## Ecosystem rules

Kerckhoffs is a component of the Vidocq monorepo (`Vidocq/vidocq`, folder
`vidocq-preview/vidocq-components-jakartaee/vidocq-components-jakartaee-webprofile/kerckhoffs`).
The rules below are shared by every Vidocq component; the summary is self-contained, the
**full text lives in `vidocq-workspace/AGENTS.md`** (<https://codefloe.com/Vidocq/vidocq-workspace>). In case
of local divergence, the brick-specific sections further down take precedence.

- **Branch + pull request.** `main` is protected: it requires signed commits and green
  `pr-validate` / `governance-checks` checks. Work on a branch, open a PR, never push to `main`.
- **Signed and signed-off commits** — `git commit -S -s`: GPG signature (key registered in
  `Vidocq/governance`, CLA signed) and DCO `Signed-off-by` trailer (see `CONTRIBUTING.md`).
- **Conventional Commits in English**, with the project ticket when there is one.
- **AI provenance** — when an AI tool helped, add a `Co-Authored-By: <tool> <email>`
  trailer. It is a provenance record, not a claim of co-authorship: author and committer
  stay the human.
- **Mandatory TDD** — test (or TCK scenario) first; red → green → refactor.
- **Java Modules** — strict `module-info.java`, minimal `exports`, no unjustified `opens`,
  no classpath. Say "Java Modules" / "Java module", **never "JPMS"**.
- **Zero runtime dependency beyond the Jakarta API** this brick implements. Build tooling
  may take a dependency when justified in the PR and named in the module's reference page.
- **A brick depends on APIs; the Vidocq runtime extension assembles** — Kerckhoffs ships the
  Jakarta Security API at `compile` scope; the Authentication, Authorization, Servlet, CDI,
  Interceptor and EL APIs are `provided`. Kerckhoffs never depends on a Foy, Vauban, Peano,
  Mansart or Champollion implementation: the Vidocq runtime extension picks them.
- **A build compatible extension works at build, and only there** — see
  `vidocq-workspace/AGENTS.md` and `docs/writing-a-build-compatible-extension.md`.
- **Static code generation over runtime reflection** — Class-File API (JEP 484) and APT at
  build time; no dynamic proxies, no ASM/Byte Buddy. AOT-compatible.
- **Virtual threads** for I/O; no platform-thread pool without a documented reason.
- **SonarQube before every code push** — run the local branch analysis and fix new issues
  (`vidocq-workspace/AGENTS.md`, "Code quality").
- **`BUG.md` / `BENCH.md`** — every reproducible bug goes in `BUG.md`; every performance figure
  goes in `BENCH.md` before it may appear in a README or a commit message.
- **English everywhere** — code, Javadoc, comments, commits, CI, issues/PRs and every
  Markdown file. Exchanges with the maintainer stay in French.
- **Docs** in `docs/en` as an Antora component, English-only (see below).

## Security-brick rules

This brick decides who is allowed in. On top of the rules above (PLAN.md §6): constant-time
comparison of secrets, wipe `char[]`/`Password` after use, never log a credential, rotate the
session id on login, fail closed, write the negative test before the positive one.

## Prerequisites

- **Java 25** + **Maven 3.10.0** (`.sdkmanrc` provided — use `sdk env`)
- `jakarta.security.enterprise:jakarta.security.enterprise-api:4.0.0` is already modular
  upstream (module `jakarta.security`; it `requires transitive jakarta.security.auth.message`,
  `jakarta.servlet` and `jakarta.json`) — no Vidocq fork needed.

## Essential Commands

From the monorepo root (Foy, Vauban, Peano and Champollion are built in the same reactor with `-am`):

```bash
./mvnw -ntp -pl vidocq-preview/vidocq-components-jakartaee/vidocq-components-jakartaee-webprofile/kerckhoffs -am verify
```

From this folder:

```bash
./run-official-tck-security-4.0.sh     # official TCK smoke set, from its sources, on the Kerckhoffs container (kerckhoffs-tck/BASELINE.md)
./run-official-tck-security-4.0.sh app-mem app-mem-basic   # selected applications
```

Never install into `~/.m2` from a branch build: `-Dmaven.repo.local=<scratch>/m2
-Dmaven.repo.local.tail=$HOME/.m2/repository`.

## Conventions

- **Maven groupId**: `io.vidocq.jakartaee.kerckhoffs`; the monorepo's single version (root POM), parent
  `io.vidocq:vidocq-parent`. Foy, Vauban, Peano and Champollion are taken at `${project.version}`.
- **Java modules** (artifacts `kerckhoffs-<name>`, see PLAN.md §4): `io.vidocq.jakartaee.kerckhoffs.core`,
  `…cdi` (the build compatible extension `KerckhoffsExtension`, interceptors, start check),
  `…authentication` (`ServletContainerProfile`), `…authorization` (`ConstraintPolicyFactory`,
  `ConstraintPolicy`), `…foy` (the adapter to Foy's hooks). `kerckhoffs-it-other-containers` does
  not exist yet (K6).
- **Packages**: `io.vidocq.jakartaee.kerckhoffs.core.internal.*` = implementation, exported only qualified
  (`to` the Kerckhoffs modules that use it); each other module exports its single package.
- Licence header from `etc/license-header.txt` on every `.java` file.
- Commits: see "Ecosystem rules" above.

## TDD — Test-Driven Development (mandatory)

Red → green → refactor, one spec chapter at a time, following the PLAN.md milestones. Cite the
spec section in commit messages / PR descriptions (e.g. "Security 4.0 §3.4.3 in-memory store").

## TCK — Technology Compatibility Kit

Target: the Jakarta Security 4.0 TCK (`jakartaee/security`, tag `4.0.0-RELEASE`, directory
`tck/`). The runner (`kerckhoffs-tck`, `-Ptck`) holds the Arquillian container on Foy; the
per-application results are in `kerckhoffs-tck/BASELINE.md`, the runner of the assembled runtime is
`vidocq-runtime-tck-kerckhoffs-security`. A result is a compatibility measurement:
**never claim certification** from it, nor from a partial or local run. `ci.tck.command` of the
root POM runs the smoke set (`./run-official-tck-security-4.0.sh`, the green applications): a pull
request runs no TCK, the `TCK nightly` workflow of the monorepo runs it once a day, on demand on a
branch (tag `KERCKHOFFS`) and for a release. Do not use the 5.0.0-M* tags: they are
Jakarta EE 12 work.

## AI Principles — Collaboration on This Repository

- **Plan mode by default** on any structural change (new module, new SPI, a change to the Foy
  hook, a change of Authentication/Authorization strategy).
- When the workspace review agents are available (`vidocq-workspace/.claude/agents/`), use
  **`java-modules-guardian`**, **`classfile-codegen`**, **`virtual-threads-reviewer`** and
  **`dependency-gatekeeper`** proactively on `module-info.java`, codegen, concurrent code, or
  `pom.xml` changes.

## Documentation (Antora) conventions

The documentation lives in `docs/en` as an Antora component aggregated by **vidocq-docs**, which
provides a shared UI bundle. **Never customise the UI per project.** Mirror **Vauban**'s
`docs/en` layout. English-only (vidocq-docs ADR 0004).

- `docs/en/antora.yml` → `name: kerckhoffs`, `prerelease: true` on `main`, `project-version`.
- Canonical navigation: `index` → `getting-started` → `usage` → `concepts` → `internals` → `tck`
  → `performance` → `reference` → `migration`, plus `whats-new`. The component has them all but
  `performance`, which waits for a first entry in `BENCH.md`.
- `performance` carries only figures that have an entry in `BENCH.md`; `tck` comes before it.
- `index.adoc`: `= Kerckhoffs`, `:description:`, `[.lead]`, `== Origin of the name`,
  `== At a glance`, ecosystem links. The logo (`kerckhoffs-logo.png`) is a temporary one generated
  with ChatGPT; replace it when a designed one exists.

## Terminology

Use **Java Modules** (or **Java module**) for the Java Platform Module System. Do **not** use
the abbreviation **JPMS** — in prose, identifiers, or documentation.

**"Module" means a Java module, and only that** (#764). In identifiers, keep
`module` where the code deals with Java modules (descriptors, the module path,
layers, `module-info` generation), as in `*-module-it` / `…moduleit`. A Maven
module is a *project* (`subproject` in Maven 4 terms), never `module`. In prose,
say "Java module" when the context does not make it obvious. Full rule: the
Terminology section of the workspace `AGENTS.md`.
