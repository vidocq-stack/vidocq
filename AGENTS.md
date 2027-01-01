# AGENTS.md

Instructions for coding agents (Claude Code, Codex, ...) working in the Vidocq monorepo. `CLAUDE.md` imports this
file. Each component keeps its own `AGENTS.md` in its folder: read it before changing that component; it takes
precedence there.

## Layout

See `README.md`. In short: `vidocq-parent/` (the parent of every project), `vidocq-components/` (stable bricks by
family), `vidocq-preview/` (usable, not complete or not certified: kerckhoffs, noether), `vidocq-incubator/` (built
and tested, never released: tassis), `vidocq-runtime/` (the runtime, its extensions, Maven plugin, CLI and BOM).
`components.json` lists every component with its PR title tag, folder and maturity level.

**Coordinates name the family of the specification, folders do not** (Vidocq/vidocq#1477). A brick's groupId, Java
modules and packages are `io.vidocq.jakartaee.<brick>` (a Jakarta EE specification), `io.vidocq.microprofile.<brick>`
(a MicroProfile one) or `io.vidocq.transport.<brick>` (Chappe), whatever its folder and maturity level: a brick that
moves from `vidocq-incubator/` to `vidocq-preview/` or `vidocq-components/` keeps its coordinates, and the profile
(core, web, full) is never part of them. A new brick takes the family of its specification from its first commit. The
Jakarta EE extensions of the runtime share `io.vidocq.runtime.extensions.jakartaee` (folder
`vidocq-runtime-extensions-jakartaee/`), the MicroProfile ones `io.vidocq.runtime.extensions.microprofile`.
Configuration keys keep `io.vidocq.<brick>.*` and `vidocq.*`. The names of 0.5 and their replacement are in
`LegacyCoordinates` of `vidocq-runtime-tooling`, which `vidocq doctor --fix` applies to an application; the
extensions 1.0.0 removed (Flyway, Liquibase) are in `RemovedExtensions`, which `vidocq doctor` reports and
`vidocq extension remove` still removes.

## Build

- Java 25 (Temurin) and Maven 3.10.0, pinned in `.sdkmanrc`. Always the wrapper at the root: `./mvnw`.
- `./mvnw install` builds the whole reactor. `-pl <path> -am` builds one project and what it needs.
  `./fastbuild.sh` cleans and builds it in parallel (`-T 1C`, `--no-clean` keeps `target/`); `--changed` only what the branch
  changed and what depends on it (gitflow-incremental-builder, off by default, `-Dgib.disable=false`; not in a git
  worktree, which it cannot read; its settings are in `.mvn/maven.config`, which a `-D` on the command line
  overrides); `--tests` runs the tests; `--repo <dir>` builds into a scratch repository.
- A project that compiles with an annotation processor of the reactor names it in its `<annotationProcessorPaths>`
  and as a dependency of its `maven-compiler-plugin` (type `pom`, every transitive dependency excluded): Maven orders
  the reactor by the latter only. Without it, a parallel build compiles the project before its processor, or with an
  older one from the repository. `pr.yml` checks it (`.forgejo/scripts/check-processor-order.py`).
- One version for the whole repository, in the root POM. A brick depends on another at `${project.version}`.
- The release builds with `-P '!incubator'`. A component's official TCK runs behind its `tck` profile, or its
  `run-official-tck-*.sh` script; `ci.tck.projects` / `ci.tck.command` in a component's root POM name what the TCK
  workflow runs: once a day, on demand (`TCK nightly`, dispatched on a branch with the component tags) and for a
  release. A pull request runs no TCK. The former name `ci.tck.modules` is still read, with a warning, when
  `ci.tck.projects` is absent; do not use it in a new POM.
- The nightly build (`.forgejo/workflows/nightly.yml`) builds and tests the whole reactor with `-P '!incubator'`,
  as the release does: `vidocq-preview/` is in it, `vidocq-incubator/` is tested by its pull requests and push builds
  only. Its verdict, which a release requires (`.forgejo/scripts/release-gate.py`), is the build and tests, the
  dependency gate (OSV) and the Trivy scan of the example images. The SonarQube quality gate of main is a report
  there: a red one sets the commit status `nightly / sonar` and alerts Slack, and blocks nothing; each pull request
  passes its own blocking analysis. The commit status `nightly / tests` records the build-and-test verdict alone.
- The Open Liberty integration tests (`*-it-openliberty`) run in the nightly build, which reports a failure on Slack.
  A pull request runs only those of a component whose poms or test project it changes, and all of them when it changes
  the root pom or `vidocq-parent` (`.forgejo/scripts/liberty-its.py`).
- Never install into `~/.m2` from a branch build: `-Dmaven.repo.local=<scratch>/m2
  -Dmaven.repo.local.tail=$HOME/.m2/repository`.
- An IDE that reads the project through m2e (VS Code, Eclipse) compiles into `target-ide/`, never into `target/`:
  profile `ide-output` of `vidocq-parent`. `target/` holds what Maven built, and nothing else.

## Working rules

- **Short-lived branches, small pull requests.** No feature on top of a feature: what another branch needs merges
  first; incomplete is fine if nothing breaks.
- **A shared API change fixes every caller in the same pull request.** CI builds every downstream project of a
  change; there are no companion branches any more.
- **A change under `vauban/` goes in its own pull request, with its own test in `vauban/`** reproducing the problem
  without the project that found it. It must pass the CDI TCK and every stable dependent.
- **Maturity levels**: an unusable component lives on `main` in `vidocq-incubator/`, never on a long-lived branch; a usable
  but incomplete or uncertified one in `vidocq-preview/`. A move to the next level is one commit: move the folder to the
  same group path, update the grouping POMs, `components.json` and the BOM.
- `BUG.md` and `BENCH.md` stay per component, in its folder. A bug id is unique across the monorepo:
  `pr.yml` refuses one that another entry already holds, on `main` or at the pull request's base
  (`.forgejo/scripts/check-bug-ids.py`); take the next free id.
- **Testing and reporting**: before recording a bug, opening an issue, or running a fuzz, chaos, soak, security or
  performance test, read `TESTING-AND-REPORTING.md` of `Vidocq/governance`: the format of a `BUG.md` entry, how to
  pick an id, the issue templates (`.forgejo/ISSUE_TEMPLATE/`), and how a crashing input or a possible vulnerability
  is kept private until its fix.
- **Releases**: `x.y.0` is a full release of the reactor from `main`; `x.y.Z` (`Z > 0`) is a patch release from
  `maintenance/x.y`, which publishes only the projects changed since the previous release of the line, with the
  projects of `.forgejo/release-patch.json` (header of `.forgejo/workflows/release.yml`), among them the build root,
  for the aggregate SBOM it carries. A fix for a patch release merges into `main` first, then a pull request
  cherry-picks it into `maintenance/x.y`. A patch cannot carry a change to a parent or grouping pom, nor a change that
  breaks the binary or source compatibility of a published project: those wait for the next `x.y.0`. A green release
  run is not a receipt: its `release-evidence-<version>` artifact is (`bundle.json`, `publication.json`; README,
  "Release evidence").

## Pull request titles

```
[WIP] [NOETHER] fix(persistence): flush order on nested transactions (#123)
[VAUBAN][CASSINI] refactor(spi): rename BeanSource to BeanOrigin
[RUNTIME] feat(dev): hot reload of static resources
```

`[WIP]` first (Forgejo blocks the merge button on it), then one tag per component touched (`components.json`), plus
`[BOM]`, `[TCK]`, `[BUILD]` (root POM, `.mvn/`, grouping POMs), `[CI]` (`.forgejo/`), `[DOCS]` (documentation only).
Then the Conventional Commits title, in English. The title check warns for now; it will block.

## Terminology

"Module" means a Java module, and only that (#764). In identifiers, keep `module` where the code deals with Java
modules (descriptors, the module path, layers, `module-info` generation), as in `*-module-it` / `…moduleit`. A Maven
module is a *project* (`subproject` in Maven 4 terms), never `module`. In prose, say "Java module" when the context
does not make it obvious, and never JPMS. Full rule: the Terminology section of the workspace `AGENTS.md`.

## Ecosystem rules

The rules of the whole ecosystem (Java Modules, static code generation, zero runtime dependency, a brick depends on
APIs and its runtime extension assembles, build compatible extensions work at build only, TDD, virtual threads,
English, signed and signed-off commits with the human as author and AI assistance in `Co-Authored-By:`, SonarQube
before a push) are in `AGENTS.md` of `Vidocq/vidocq-workspace`, which prevails.
