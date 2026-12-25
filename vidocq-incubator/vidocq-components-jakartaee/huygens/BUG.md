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
