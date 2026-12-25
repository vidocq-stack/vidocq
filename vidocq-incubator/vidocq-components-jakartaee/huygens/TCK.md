# Jakarta Concurrency 3.1 TCK — Huygens

Local runs of the official TCK (`jakarta.enterprise.concurrent:jakarta.enterprise.concurrent-tck:3.1.1`)
against Huygens as the Vidocq runtime assembles it. **A local run is not a certification claim.**

Runner: `vidocq-runtime/vidocq-runtime-integration-tests/vidocq-runtime-tck-huygens-concurrency`
(behind the `tck` Maven profile), modeled on `vidocq-runtime-tck-foy-servlet`. Each test WAR boots
`VidocqBootstrap` with the foyer-servlet, naming and staging huygens extensions; surefire scans the TCK
jar. EJB vehicles are excluded (no EJB container in the runtime, maintainer decision) — see the
runner's `tck-excludes.txt`.

## Smoke — 2026-12-25 (`api.ManagedExecutors`, `api.ManagedTaskListener`, `api.ManagedTask`)

16 tests: **16 pass, 0 failure, 0 error** (baseline was 4 pass / 2 failures / 4 errors on
`ManagedExecutorsTests` alone).

| Test class | Tests | Result |
|---|---|---|
| `api.ManagedExecutors.ManagedExecutorsTests` | 10 | 10 pass |
| `api.ManagedTaskListener.ManagedTaskListenerTests` | 4 | 4 pass |
| `api.ManagedTask.ManagedTaskTests` | 2 | 2 pass |

Fixed since the baseline:

1. **`<env-entry>` support** (the 4 baseline errors) — foyer parses the declarations into
   `WebAppDescriptor.EnvEntryDef`, carries them to the deployed context, and the foyer-servlet
   extension binds them in `java:comp/env` through an `EnvEntriesProvider` naming bean
   (commits `dc17792a47`, `aac9068a8c`, `b8060cf45d`).
2. **`isCurrentThreadShutdown`** (the 2 baseline failures) — the TCK initializes its probe
   field to `true` and submits the thread returned by `newThread()` as a `Runnable`; on an
   unstarted **virtual** thread `run()` is a no-op (JDK 25), so the probe never ran. The
   default `ManagedThreadFactory` now creates **platform** threads — the spec default
   (`@ManagedThreadFactoryDefinition.virtual()` defaults to `false`), decision D4 revised by
   the maintainer on 2026-12-25. The executors' own pools stay on virtual threads.
3. **`ManagedTaskListener` callbacks** (the 4 baseline timeouts) — the plain executor had no
   listener wiring at all; `submit` now notifies submitted/starting/done (done carries the
   failure, aborted then done on a cancellation) through `ManagedFutureTask`, and the
   scheduled executor's failure path was aligned on the spec javadoc (taskDone carries the
   failure; taskAborted is cancellation-only).

Fixed during the baseline: the 6 original `NullPointerException`s (test-class `@Resource` fields never
injected) — `VidocqCdiTestEnricher` now resolves `@Resource` fields through CDI by type
(`vidocq-runtime-arquillian`, commit `4d5625b164`).

## Open gaps for the full run

1. ~~**`<env-entry>` support**~~ — done (see above).
2. ~~**`isCurrentThreadShutdown`**~~ — done (D4 revised, platform default factory).
3. ~~**`ManagedTaskListener` callbacks**~~ — done on `submit`; `invokeAll`/`invokeAny` still
   delegate to the JDK executor without listener notification (documented follow-up).
4. Some web test classes contain EJB-flavored **methods** (e.g.
   `ManagedExecutorDefinitionWebTests#testCopyCompletableFutureEJB`): method-level excludes to add
   with reasons when the full run reaches them.
5. Signature tests (`spec.signature.SignatureTests`) need `jimage.dir` and
   `signature.sigTestClasspath` (set in the runner pom) — not yet exercised.
6. The full run (all web-vehicle classes) has not been executed yet.
