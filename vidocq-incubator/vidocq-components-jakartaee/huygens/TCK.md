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

## Full run — 2026-12-26 (all web-vehicle classes, EJB vehicles excluded)

135 tests: **31 pass, 28 failures, 44 errors, 10 skipped**. All `api.*` classes pass except
`ContextServiceTests` (4 failures), `LastExecutionTests` (3), `TriggerTests` (1).

Note: a first full run showed 76 errors caused by a stale `vauban-core` jar in the scratch
Maven repository (a remote SNAPSHOT re-resolution had replaced the branch build, losing
`RequestContext.captureRequest()`). Rebuilding the scratch repository from the branch and
running with `-nsu` fixed it — **always pass `-nsu` with the scratch repository**.

Failure triage (details in the session notes, `huygens-tck-full-triage.md`):

| Category | Tests | Cause | Action |
|---|---|---|---|
| `maxAsync`/`hungTaskThreshold` refused (H4 decision) | ~5 classes | deployments using these definition attributes are refused | maintainer arbitration: implement or exclude |
| Transactions (`spec.*.tx`) | 14 | no `TransactionManager` in the assembled runtime (D11 open) | maintainer arbitration (D11) or exclude |
| Forbidden API (lifecycle methods from a managed thread) | 10 | no `IllegalStateException` guard | implement the guard |
| `ContextServiceTests` null instance | 4 | NPE instead of `IllegalArgumentException` | quick fix |
| `LastExecutionTests` | 3 | wrong last-execution result | investigate |
| `TriggerTests` skip | 1 | skip semantics | investigate |
| EJB inside web classes | ~9 | no EJB container (maintainer decision) | method/class excludes |
| `DeploymentDescriptorWebTests` | 1 | qualifier definitions via web.xml produce no bean (H4 limitation) + ambiguous MTF | gap in definition support |
| `SignatureTests` | 1 | no `sig_25` signature file in TCK 3.1.1 | exclude with reason |
| Servlet propagation (classloader/JNDI/security) | 3 | servlet output without SUCCESS | investigate |
| `VirtualWebTests`, `ContextPropagationWebTests` | 21 | deployment/URL enrichment failures, cause under read | investigate |

## Remaining follow-ups

1. `invokeAll`/`invokeAny` listener notification (documented follow-up of the listener wiring).
2. Method-level excludes for EJB-flavored methods inside web test classes, with reasons.
3. The `run-official-tck-concurrency-3.1.sh` script and `ci.tck.command` in the brick POM.

## Full run #4 — 2026-12-26 (after the ForbiddenAPI guard and the first method excludes)

170 tests: **130 pass, 28 failures, 12 errors, 13 skipped** (run #3 was 99 pass).

Fixed since run #3: the executor lifecycle guard (spec provider requirements —
`shutdown`/`shutdownNow`/`isShutdown`/`isTerminated`/`awaitTermination` always throw
`IllegalStateException`, a stopped `ManagedThreadFactory` refuses `newThread`;
ForbiddenAPIServletTests 10/10), the spec-default context treatments, the mansart
`UserTransaction` wiring, and the `@Resource` EE injection layer (vauban-ee).

New method excludes (reasons in `tck-excludes.txt`): three methods driving
`...OnEJBServlet`/`ContextServiceDefinitionFromEJBServlet` servlets whose `@EJB` fields
stay null (no EJB container), and three security/JSP-vehicle methods (`login failed`,
HTTP 500 on `jspTests.jsp` — no kerckhoffs, no ibarra in the runner).

Remaining failure clusters (40 tests):

| Cluster | Tests | Cause |
|---|---|---|
| Serializable contextual proxies | 4 | `ContextualProxyFactory` refuses `Serializable` interfaces; the TCK serializes the proxy and runs it in a **other web module** (creator classloader/JNDI context must survive) |
| Transactions over JDBC (`spec.*.tx`) | 14 | no `@DataSourceDefinition` processing + Derby in the runner |
| web.xml concurrency definitions | 7 | `<managed-executor>` etc. not parsed (foy `WebXmlParser`) — `VirtualWebTests` 6, `DeploymentDescriptorWebTests` 1 |
| `LastExecution` / `Trigger` / `InheritedAPI` | 6 | result/skip/timing semantics gaps |
| `AnnotationWebTests` qualifiers | 2 | qualifier resolution on definition annotations |
| `testCopyWithContextCapture` | 1 | third-party context type must be cleared from the async context |

## Full runs #5 and #6 — 2026-12-26 (TckLifecycleShim; migration to fix/huygens-contract)

Run #5 (feat/huygens-concurrency) and run #6 (fix/huygens-contract, after the rebase on
main 5ccf77a42d and the cherry-pick of the TckLifecycleShim) give **identical results,
class by class**: 164 tests, **136 pass, 18 failures, 10 errors, 13 skipped**. The eight
audit contract fixes moved no TCK result.

Fixed since run #4: the Arquillian Local protocol skips `@BeforeEach`/`@AfterEach`
entirely — the `TckLifecycleShim` (runner test-scope JUnit 5 extension) runs the bodies
once per method for Arquillian tests only (LastExecution 4/4, InheritedAPITests 4/4,
InheritedAPIServletTests 7/7), and `Trigger.skipRun` is consulted on every run including
the first, with `SkippedException` from `get()` (TriggerTests 2/2).

New method exclude (reason in `tck-excludes.txt`):
`AnnotationWebTests#testAnnotationDefinesManagedScheduledExecutor` delegates to a
`@Stateless` bean injected through `@EJB` (no EJB container, maintainer decision
2026-12-26). It carried a unique assertion (max-async = 2 and context capture on the
annotation-defined `ScheduledExecutorE`) that no other vehicle carries; the maintainer
accepted the loss rather than add an EJB container.

Remaining failure clusters (27 tests):

| Cluster | Tests | Cause |
|---|---|---|
| Transactions over JDBC (`spec.*.tx`) | 14 | no `@DataSourceDefinition` processing + Derby in the runner — maintainer-approved design: incubator annotations brick, the BCE generates the driver mapping, mansart pool, JNDI binding |
| web.xml concurrency definitions | 8 | `<managed-executor>` etc. not parsed (foy `WebXmlParser`) — `VirtualWebTests` 6, `DeploymentDescriptorWebTests` 1 (the deployment itself fails), `AnnotationWebTests#testAnnoDefinedManagedThreadFactoryQualifersWeb` 1 (the DD must overwrite the annotation qualifiers) |
| Serializable contextual proxies | 5 | the TCK serializes the proxy and runs it in another web module (creator classloader/JNDI context must survive) — `ContextPropagationWebTests` 3 (incl. `testCopyWithContextCapture`), `ContextPropagationServletTests` 2 |
