# AGENTS.md

Instructions for coding agents (Codex, Claude Code, ...) working on the Huygens brick.
`CLAUDE.md` only imports this file (`@AGENTS.md`): edit the rules **here**.

> Christiaan Huygens (1629–1695) built the pendulum clock (*Horologium Oscillatorium*, 1673):
> precise timekeeping, oscillation regulated from outside the swinging body. Huygens implements
> **Jakarta Concurrency 3.1**: execution is managed and scheduled by the container, and the
> context of the submitting thread travels with the task.

**Status: milestones H1–H5 (except JNDI) complete (2026-12-25) — managed executors on
virtual threads, context propagation around the spec SPI, scheduling with triggers and
`@Schedule`, the CDI wiring (`@Asynchronous`, default injectable beans, the four
`*Definition` annotations, frozen-extension proof), `ManagedThreadFactory` with its
definition annotation, and the module-path proof vehicle `huygens-cdi-vauban-module-it`;
102 tests green in `huygens-core`, 38 in `huygens-cdi-vauban`, SonarQube gate green.
Next: JNDI default names (H5, D5 — needs a vidocq-runtime Huygens extension), then H6
(transaction/security propagation) and H7 (official TCK).** Read
[PLAN.md](PLAN.md) before any
change — it is the design of record (spec scope, structuring questions Q1–Q4, Java Modules
layout, TCK plan, milestones H0–H7). Structural decisions marked "to validate" there need the
maintainer's sign-off first; decisions D1–D6 were signed off on 2026-12-25.

## Ecosystem rules

Huygens is one brick of the Vidocq monorepo. The full rules live in the workspace
`AGENTS.md` (<https://codefloe.com/Vidocq/vidocq-workspace>) and the monorepo root
`AGENTS.md`; the summary below is self-contained. In case of local divergence, the
brick-specific sections further down take precedence.

- **Branch + pull request.** `main` is protected: signed commits and green `pr-validate` /
  `governance-checks`. Work on a branch, open a pull request, never push to `main`.
  PR title tag: `[HUYGENS]` (see `components.json`).
- **Signed and signed-off commits** — `git commit -S -s` (GPG signature + DCO trailer).
- **Conventional Commits in English**, with the project ticket when there is one
  (tracking issue: vidocq#72).
- **AI provenance** — `Co-Authored-By: <tool> <email>` on the commits an AI helped produce.
- **Mandatory TDD** — write the test (or the TCK scenario) before the code.
- **Strict Java Modules** — every module has its own `module-info.java`, minimal `exports`,
  no unjustified `opens`, no classpath. Never the abbreviation JPMS: say Java Modules.
- **Zero external dependency for what ships** — published modules depend only on the Jakarta
  APIs they implement or consume.
- **A brick depends on APIs; the runtime extension assembles** — Huygens never depends on
  Vauban, Mansart, Kerckhoffs or Foy implementations. Context propagation goes through the
  spec's own SPI `jakarta.enterprise.concurrent.spi.ThreadContextProvider`, implemented by
  container adapters (`huygens-cdi-vauban`, the documented engine-adapter exception).
- **Virtual Threads everywhere for I/O** — `Executors.newVirtualThreadPerTaskExecutor()` by
  default, no platform-thread pool without a documented reason.
- **English is the official project language** — code, Javadoc, comments, and every Markdown
  file. Exchanges with the maintainer stay in French.
- **Traceability** — reproducible bugs go in `BUG.md` (id unique across the monorepo,
  checked by `.forgejo/scripts/check-bug-ids.py`); every performance figure goes in `BENCH.md`
  with date, hardware/JVM, exact command, raw results and delta.
- **Incubator rules** — this brick lives in `vidocq-incubator/`: built and tested, never
  released, not in the BOM; the release builds with `-P '!incubator'`. A move to
  `vidocq-preview/` is one commit (folder, grouping POMs, `components.json`, BOM).

## Build

From the monorepo root (this worktree), never from this folder:

```bash
./mvnw -pl vidocq-incubator/vidocq-components-jakartaee/huygens -am verify   # this brick
./fastbuild.sh --changed --repo <scratch>/m2                                 # what the branch changed
```

Never install into `~/.m2` from a branch build: add `-Dmaven.repo.local=<scratch>/m2
-Dmaven.repo.local.tail=$HOME/.m2/repository`, or stop at `verify`.

## Brick-specific rules

- The spec API (`jakarta.enterprise.concurrent:jakarta.enterprise.concurrent-api`) is a
  `compile` dependency of `huygens-core` and reaches applications transitively; every other
  API (CDI, Transactions, ...) is `provided` and brought by the future Vidocq runtime
  extension.
- The official TCK runs behind the `tck` profile / `run-official-tck-concurrency-3.1.sh`
  (to be written at H7), never in a pull request; results are recorded in `TCK.md` and a
  local run is not a certification claim. Read `TESTING-AND-REPORTING.md` of
  `Vidocq/governance` before any TCK, fuzz, chaos, soak, security or performance run.
- Before the first push of a pull request, run the SonarQube analysis on the changes
  (monorepo root `AGENTS.md`, "Code quality" section) and fix every new issue.
