# Huygens

**Jakarta Concurrency 3.1** implementation for the Vidocq ecosystem — managed executors,
scheduling and context propagation, on virtual threads, with strict Java Modules and zero
third-party dependency.

> Christiaan Huygens (1629–1695) built the pendulum clock (*Horologium Oscillatorium*, 1673):
> precise timekeeping, oscillation regulated from outside the swinging body. Huygens brings
> the same idea to the platform: execution is managed and scheduled by the container, and the
> context of the submitting thread travels with the task.

**Status: incubator, milestone H1 (2026-12-25) — the `ManagedExecutorService` contract runs on
virtual threads (16 tests green); context propagation and `ContextService` are H2.** Built and
tested, never released, not in the BOM. The design of record is [PLAN.md](PLAN.md);
agent rules are in [AGENTS.md](AGENTS.md). Tracked in
[vidocq#72](https://codefloe.com/Vidocq/vidocq/issues/72), target release 1.1.0 (Web Profile
part 1) per `vidocq-runtime/ROADMAP.md`.

## Layout

| Module | Content |
|---|---|
| `huygens-core` | The implementation: `ManagedExecutorService`, `ManagedScheduledExecutorService`, `ManagedThreadFactory`, `ContextService`, triggers, and the snapshot/restorer machinery around the spec SPI `jakarta.enterprise.concurrent.spi` (milestones H1–H6) |
| `huygens-cdi-vauban` | (planned, H2) a `ThreadContextProvider` for the CDI contexts on Vauban + the build compatible extension |
| `huygens-tck` | (planned, H7) the official TCK runner, behind the `tck` profile |

The spec API `jakarta.enterprise.concurrent:jakarta.enterprise.concurrent-api` (module
`jakarta.concurrency`) is a `compile` dependency of `huygens-core` and reaches applications
transitively; every other API is `provided`.

## Build

From the monorepo root:

```bash
./mvnw -pl vidocq-incubator/vidocq-components-jakartaee/huygens -am verify
```

## License

Disjunctive triple license: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later. See `LICENSE`,
`NOTICE` and `CONTRIBUTING.md`.
