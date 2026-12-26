# BUG.md — Huygens

Reproducible bugs (internal issue, regression, incorrect behavior not yet fixed).
Entry format: `short id · date · symptom · minimal repro · cause hypothesis · status`.
A bug id is unique across the monorepo and the repositories around it; take the next free id
(`.forgejo/scripts/check-bug-ids.py` refuses a duplicate). Read `TESTING-AND-REPORTING.md` of
`Vidocq/governance` before recording an entry.

## BUG-20261225-01 — shutdownNow() leaves delayed tasks queued and their futures never completed

- **Date**: 2026-12-25
- **Status**: FIXED (`feat/huygens-concurrency`): `shutdownNow` snapshots the whole delay queue
  (`toArray`) instead of polling it, cancels every queued task and clears the queue.
  `HuygensManagedScheduledExecutorServiceTest.shutdownNowDrainsAndCancelsTheQueuedTasks` (red, then green).
- **Module**: `huygens-core` (`HuygensManagedScheduledExecutorService.shutdownNow`).
- **Symptom**: after `shutdownNow()`, a task scheduled with a future delay stays in the queue, is never
  cancelled, and its `ScheduledFuture.get()` blocks forever; the drained list returned to the caller is
  empty although tasks were waiting.
- **Minimal repro**: `scheduler.schedule(task, 10, SECONDS); scheduler.shutdownNow();` — the returned
  list is empty and `future.isCancelled()` is false.
- **Cause**: the drain loop used `DelayQueue.poll()`, which only returns elements whose delay has
  expired; tasks still waiting for their run time were invisible to it.

## BUG-20261226-63 — Trigger.skipRun never invoked; skipped runs and SkippedException unreachable

- **Date**: 2026-12-26
- **Status**: FIXED (`fix/huygens-contract`, commit 791a6d3656): `skipRun` is consulted before every
  run, the first included; a skipped run is rescheduled and, once skipped, `get()` throws
  `SkippedException` directly; an unchecked trigger exception becomes its cause.
- **Module**: `huygens-core` (`HuygensScheduledFuture.run`).
- **Citation**: API Javadoc `Trigger.skipRun` — "@return true if the task should be skipped and
  rescheduled." ; "Once this task is skipped, the state of its Future's result will throw a
  SkippedException." ; "Unchecked exceptions will be wrapped in a SkippedException."
  (audit rows E4, E5, F2 — root cause A, critical).
- **Symptom / expected vs observed**: expected `skipRun` consulted before each run and a skipped run
  surfacing as `SkippedException` from `get()`; observed `skipRun` calls: 0 (only consulted from the
  second run on, behind a `lastExecution != null` guard that a one-shot trigger never reaches) and
  the task ran anyway (runs: 1).
- **Minimal repro**: `Trigger` whose `skipRun` returns true on the first call;
  `executor.schedule(task, trigger)` — the task runs and `future.get()` returns normally.
- **Cause**: the `skipRun` consultation was guarded by `lastExecution != null`, so it could only
  fire from the second run on; nothing recorded a skip on the `Future`.
- **Proof**: `ScheduleTriggerTest.skipRunTrueSkipsTheRunAndFutureResultIsSkippedException`,
  `skipRunUncheckedExceptionIsWrappedInSkippedException`, `zonedTriggerCallbacksAreInvoked`
  (red, then green; the `Date` variants bridge to the `ZonedTrigger` variants through the API
  default methods).

## BUG-20261226-64 — taskSubmitted not re-invoked on reschedule (lifecycle table sequence 1B)

- **Date**: 2026-12-26
- **Status**: FIXED (`fix/huygens-contract`, commit 8ffb2a67b4): `HuygensScheduledFuture` notifies
  `taskSubmitted` before every re-enqueue (fixed rate, fixed delay, `Trigger`), ahead of the enqueue
  so the event precedes the next run's `taskStarting`.
- **Module**: `huygens-core` (`HuygensScheduledFuture.scheduleNext` / `scheduleNextTriggerRun`).
- **Citation**: API Javadoc `ManagedTaskListener`, task lifecycle table — sequences 1A–3A then
  1B–3B: after "Reschedule", `taskSubmitted` fires again (audit row A5 — root cause B, major).
- **Symptom / expected vs observed**: expected `[SUBMITTED, STARTING, DONE, SUBMITTED, STARTING,
  DONE]` over two runs; observed `[SUBMITTED, STARTING, DONE, STARTING, DONE]` — the 1B
  `taskSubmitted` was missing.
- **Minimal repro**: a `ManagedTask` with a recording listener scheduled with a two-fire
  `Trigger`; the listener sees no `taskSubmitted` before the second run.
- **Cause**: `taskSubmitted` was only invoked once, at the initial `schedule()`.
- **Proof**: `TriggerRepeatTest.listenerEventsRepeatPerRunFollowingTheLifecycleTable` (red, then
  green).

## BUG-20261226-65 — container shutdown incomplete: tasks run after shutdown, nothing cancelled or interrupted

- **Date**: 2026-12-26
- **Status**: FIXED (`fix/huygens-contract`, commit 507bc4b95f): `shutdownContainer()` applies the
  four spec steps — new submissions rejected, submitted-not-running tasks cancelled (one-shots
  included, listeners invoked through `cancel`), running threads interrupted through the delegate
  `shutdownNow`, every registered listener invoked; a task polled but never started is cancelled too
  so every `Future` terminates.
- **Module**: `huygens-core` (`HuygensManagedScheduledExecutorService.shutdownContainer`).
- **Citation**: spec 3.1 §3.2 — "When a ManagedScheduledExecutorService instance is being shutdown
  by the Jakarta EE Product Provider: 1. All attempts to submit new tasks are rejected. 2. All
  submitted tasks are cancelled if not running. 3. All running task threads are interrupted. 4. All
  registered ManagedTaskListeners are invoked." (audit rows D14, L1, L2 — root cause C, critical).
- **Symptom / expected vs observed**: expected the four steps after
  `Huygens.shutdownManagedScheduledExecutorService`; observed `execute`/`submit` accepted and the
  task RAN after shutdown (only `schedule` rejected), a pending one-shot neither cancelled nor
  listener-notified (future done: false after 15 s), a running thread not interrupted (30 s window),
  no listener event for the pending task (events: `[]`).
- **Minimal repro**: `executor.submit(blockedTask)` then facade shutdown — the thread is never
  interrupted; `executor.schedule(task, 1, HOURS)` then shutdown — the future never terminates.
- **Cause**: `shutdownContainer()` only flipped `accepting` (checked by `schedule` alone) and
  cancelled repeating tasks; the delegate executor was left running and one-shot tasks were left
  queued.
- **Proof**: `LifecycleTest.containerShutdownRejectsNewSubmissions`,
  `containerShutdownCancelsPendingTasksAndInvokesListeners`,
  `containerShutdownInterruptsRunningTasks`, `ShutdownInvariantTest` (red, then green).

## BUG-20261226-66 — close() does not throw IllegalStateException

- **Date**: 2026-12-26
- **Status**: FIXED (`fix/huygens-contract`, commit bceb46573f): `close()` throws
  `IllegalStateException` like the other lifecycle operations; the container path stays on
  `shutdownContainer()`/`shutdownNowContainer()`. Scope note: `ManagedExecutorService` carries the
  same spec sentence and its `close()` is unchanged — no contract test covers it — pending a
  maintainer decision.
- **Module**: `huygens-core` (`HuygensManagedScheduledExecutorService.close`).
- **Citation**: spec 3.1 §3.2 — "All lifecycle operations … will throw a
  java.lang.IllegalStateException exception. This includes …" (non-exhaustive list; reading A
  settled by the maintainer, Q3) (audit row D13 — root cause D, major).
- **Symptom / expected vs observed**: expected `IllegalStateException` from `close()`; observed
  nothing thrown — `close()` ran an orderly container shutdown.
- **Minimal repro**: `Huygens.defaultManagedScheduledExecutorService().close()` — returns normally.
- **Cause**: `close()` was overridden to run the container shutdown path instead of throwing like
  the other lifecycle methods.
- **Proof**: `LifecycleTest.closeThrowsIllegalStateException` (red, then green); the pre-existing
  tests that used `close()` as cleanup were switched to the container path.

## BUG-20261226-67 — zero/negative period or delay accepted in the periodic schedules

- **Date**: 2026-12-26
- **Status**: FIXED (`fix/huygens-contract`, commit 5137900c39): `scheduleAtFixedRate` and
  `scheduleWithFixedDelay` reject a period/delay <= 0 with `IllegalArgumentException`, checked on
  the given value before the sub-millisecond rounding, after the null checks (JDK argument order).
- **Module**: `huygens-core` (`HuygensManagedScheduledExecutorService.scheduleAtFixedRate` /
  `scheduleWithFixedDelay`).
- **Citation**: JDK 25 `ScheduledExecutorService` — "IllegalArgumentException - if period less than
  or equal to zero" / "if delay less than or equal to zero" (audit rows C3, C4 — root cause E,
  major).
- **Symptom / expected vs observed**: expected `IllegalArgumentException` for a zero period/delay;
  observed none — the task degenerated into a one-shot (a zero period made `repeating` false).
- **Minimal repro**: `executor.scheduleAtFixedRate(task, 0, 0, MILLISECONDS)` — accepted, runs once.
- **Cause**: the internal check only rejected negative periods, and only after the millisecond
  conversion; zero fell through to the one-shot path.
- **Proof**: `PeriodicJdkTest.fixedRateRejectsNonPositivePeriod`,
  `fixedDelayRejectsNonPositiveDelay` (red, then green).

## BUG-20261226-68 — null element accepted without NullPointerException in invokeAll/invokeAny

- **Date**: 2026-12-26
- **Status**: FIXED (`fix/huygens-contract`, commit dd283f584b): the collection and every element
  are checked eagerly in `wrapAll`, before any task is submitted.
- **Module**: `huygens-core` (`HuygensManagedExecutorService.wrapAll`).
- **Citation**: JDK 25 `ExecutorService.invokeAll`/`invokeAny` — "NullPointerException - if tasks or
  any of its elements are null" (audit rows D5, D7 — root cause F, minor).
- **Symptom / expected vs observed**: expected `NullPointerException` from the call itself; observed
  none — the null element was wrapped into a lambda and only failed inside the task.
- **Minimal repro**: `executor.invokeAll(Arrays.asList(() -> "a", null))` — no NPE at call time.
- **Cause**: `wrapAll` wrapped elements without null-checking them.
- **Proof**: `SubmitExecuteTest.invokeAllRejectsNullCollectionAndNullElement`,
  `invokeAnyRejectsNullCollectionAndNullElement` (red, then green).

## BUG-20261226-69 — invokeAny submissions get no listener events, including tasks cancelled at timeout

- **Date**: 2026-12-26
- **Status**: FIXED (`fix/huygens-contract`, commit ee5cb778bf): `invokeAny` submits every task
  through the managed path (context capture, tuning, listener callbacks) and tracks completions on a
  queue offered from `ManagedFutureTask.done()`; on any return the unfinished tasks are cancelled,
  which notifies their listeners. Scope note: `invokeAll` carries the same spec sentence and still
  delegates to the JDK executor — no contract test covers it — pending a maintainer decision.
- **Module**: `huygens-core` (`HuygensManagedExecutorService.invokeAny` / `doInvokeAny`,
  `ManagedFutureTask`).
- **Citation**: spec 3.1 §3.2 — tasks submitted via "submit(), execute(), invokeAll(), invokeAny(),
  …" register a `ManagedTaskListener` "to receive lifecycle events notifications"; JDK 25
  `invokeAny` — "Upon normal or exceptional return, tasks that have not completed are cancelled."
  (audit rows D8, G1, G4 — root cause G, major).
- **Symptom / expected vs observed**: expected listener events for `invokeAny` submissions and
  `taskAborted` with a `CancellationException` for the tasks cancelled at timeout; observed events:
  `[]` (tasks interrupted at thread level only: 2).
- **Minimal repro**: `executor.invokeAny(tasks, 300, MILLISECONDS)` with two `ManagedTask` callables
  blocking forever — `TimeoutException` is thrown but the listener sees nothing.
- **Cause**: `invokeAny` delegated to the JDK executor with wrapped callables, bypassing the managed
  submission path that carries the listeners.
- **Proof**: `SubmitExecuteTest.invokeAnyWithTimeoutThrowsTimeoutExceptionAndCancelsUnfinished`
  (red, then green).

## BUG-20261226-70 — wrong executor instance passed to listeners on the submit() path

- **Date**: 2026-12-26
- **Status**: FIXED (`fix/huygens-contract`, commit 1dfeb3e9f5): the core executor carries a
  `listenerExecutor` — itself by default, the scheduled facade when it delegates submissions to the
  core — used for every listener callback.
- **Module**: `huygens-core` (`HuygensManagedExecutorService.submitTask`, `ManagedFutureTask`,
  `HuygensManagedScheduledExecutorService`).
- **Citation**: API Javadoc `ManagedTaskListener` — "@param executor the executor used to run the
  associated Future." (audit row G1 — root cause H, minor).
- **Symptom / expected vs observed**: expected the listener to receive the executor the task was
  submitted to; observed a different instance on the `submit()` path of a
  `ManagedScheduledExecutorService` (`HuygensManagedExecutorService@…` instead of the
  `HuygensManagedScheduledExecutorService@…` submitted to; the `schedule` path passed the correct
  instance).
- **Minimal repro**: `managedScheduledExecutorService.submit(managedTask)` — the listener's
  `taskSubmitted` receives the internal core executor, not the facade.
- **Cause**: the scheduled facade delegates `submit()` to an internal core executor, which passed
  itself to the listener callbacks.
- **Proof**: `ListenerTest.normalFlowInvokesListenersInOrderWithContractArguments` (red, then green).

## BUG-20261226-71 — flaky listener tests: Future.get() returns before done() fires taskDone

- **Date**: 2026-12-26
- **Status**: FIXED (`fix/huygens-contract`): the four affected tests of
  `HuygensManagedExecutorServiceListenerTest` now await the listener's `terminal` latch (counted
  down in `taskDone`) before asserting the event list — the pattern `aCancelDuringTheRunAbortsThenCompletesTheListener`
  already used.
- **Module**: `huygens-core` (test `HuygensManagedExecutorServiceListenerTest`; no main-code
  change — `ManagedFutureTask.done()` firing `taskDone` after the future state is set is the
  JDK `FutureTask` contract).
- **Symptom**: `submitCallableNotifiesTheListenerAndCompletes`, `submitRunnableNotifiesTheListener`,
  `submitRunnableWithResultNotifiesTheListener` and `aFailingTaskGetsTaskDoneWithTheCause`
  intermittently failed with `expected: <[submitted, starting, done]> but was: <[submitted,
  starting, done]>` — the message shows the same list on both sides because the third event
  arrived between the failed `equals` and the message construction.
- **Minimal repro**: run `HuygensManagedExecutorServiceListenerTest` in a loop; roughly one run
  in six fails on the event-list assertion right after `future.get()`.
- **Cause**: JDK `FutureTask` sets the state to NORMAL (which releases `get()`) inside
  `finishCompletion()` *before* invoking `done()` on the worker thread, so `future.get()`
  returning does not imply `taskDone` has fired yet; the tests asserted the listener events
  immediately after `get()`.
- **Proof**: the class passed 5/5 re-runs before the fix and fails intermittently under load
  (it failed during a SonarQube `verify` run on 2026-12-26); after the fix the assertions wait
  on the `terminal` latch with the same 10 s timeout.
