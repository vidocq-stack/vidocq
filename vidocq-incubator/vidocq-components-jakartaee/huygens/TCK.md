# Jakarta Concurrency 3.1 TCK — Huygens

Local runs of the official TCK (`jakarta.enterprise.concurrent:jakarta.enterprise.concurrent-tck:3.1.1`)
against Huygens as the Vidocq runtime assembles it. **A local run is not a certification claim.**

Runner: `vidocq-runtime/vidocq-runtime-integration-tests/vidocq-runtime-tck-huygens-concurrency`
(behind the `tck` Maven profile), modeled on `vidocq-runtime-tck-foy-servlet`. Each test WAR boots
`VidocqBootstrap` with the foyer-servlet, naming and staging huygens extensions; surefire scans the TCK
jar. EJB vehicles are excluded (no EJB container in the runtime, maintainer decision) — see the
runner's `tck-excludes.txt`.

## Baseline — 2026-12-25 (smoke: `api.ManagedExecutors.ManagedExecutorsTests`)

10 tests: **4 pass, 2 failures, 4 errors**.

| Test | Result | Cause |
|---|---|---|
| 4 tests not needing injected fields or env lookups | pass | — |
| `manageRunnableTaskWithTaskListener` (+`AndMap`, callable variants) — 4 errors | error | `RunnableTask.lookupEnvRef()` does `InitialContext.doLookup("java:comp/env/StringValue")` from the managed thread; the runtime does not process `<env-entry>` from web.xml, so the lookup fails ("jndi test passed: false, class loading test passed: true") |
| `isCurrentThreadShutdown`, `isCurrentThreadShutdownManageableThread` — 2 failures | failure | "shutdown is set to be true when running job": the task observes shutdown=true while running. Under investigation: huygens defect (premature isShutdown) or cross-test contamination (the test class's `shutdown` field + `after()`) |

Fixed during the baseline: the 6 original `NullPointerException`s (test-class `@Resource` fields never
injected) — `VidocqCdiTestEnricher` now resolves `@Resource` fields through CDI by type
(`vidocq-runtime-arquillian`, commit `4d5625b164`).

## Open gaps for the full run

1. **`<env-entry>` support** (the 4 errors): no component of the runtime processes `env-entry`
   declarations from web.xml. The naming SPI exists (`vauban-naming`: `JndiNameProvider` beans
   aggregated by `DefaultNamingService`; `CdiInitialContextFactory` resolves through `CDI.current()`
   — the container reference is a global `AtomicReference`, so managed threads are NOT the problem).
   Design question: which component owns env-entry processing (foy parses web.xml; the runtime
   extension assembles) — see PLAN.md H7.
2. **`isCurrentThreadShutdown`** (the 2 failures): investigate, then a `BUG.md` entry.
3. Some web test classes contain EJB-flavored **methods** (e.g.
   `ManagedExecutorDefinitionWebTests#testCopyCompletableFutureEJB`): method-level excludes to add
   with reasons when the full run reaches them.
4. Signature tests (`spec.signature.SignatureTests`) need `jimage.dir` and
   `signature.sigTestClasspath` (set in the runner pom) — not yet exercised.
