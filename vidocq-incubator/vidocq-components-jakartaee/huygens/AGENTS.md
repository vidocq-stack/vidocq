# AGENTS.md

Instructions for coding agents working on Huygens (`vidocq-incubator/vidocq-components-jakartaee/huygens`,
PR title tag `[HUYGENS]`). The ecosystem rules (Java Modules, zero dependency, TDD, English,
signed commits) are in the monorepo's `AGENTS.md`, summarised from `vidocq-workspace/AGENTS.md`,
which prevails. Build from the monorepo root with its `./mvnw`.

## Scope

Huygens implements Jakarta Concurrency 3.1 without a container. `huygens-core` depends on
`jakarta.enterprise.concurrent-api` only (compile scope); the CDI and interceptor APIs are
`provided`, because the module descriptor of `jakarta.concurrency` requires them. No container,
no other Vidocq brick.

## Rules specific to this component

- Java Modules only: every artifact is an explicit Java module; tests run on the module path
  (`useModulePath` stays true).
- No `synchronized` around a blocking call. No `java.lang.reflect.Proxy` except where a task
  says so (the contextual proxies of `spi.ContextualProxyProvider` are generated classes).
- Internals live in `io.vidocq.jakartaee.huygens.core.internal`, not exported.
- `BUG.md` stays in this folder; a bug id is unique across the monorepo (see the monorepo
  `AGENTS.md`).
