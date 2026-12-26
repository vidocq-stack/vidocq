/*
 * Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License, v. 2.0 are satisfied: GNU General Public License, version 2
 * or any later version, which is available at
 * https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
 *
 * It is also made available under the European Union Public Licence v. 1.2,
 * which is available at
 * https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12
 *
 * SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
 */
package io.vidocq.huygens.core.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.CronTrigger;
import jakarta.enterprise.concurrent.LastExecution;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import jakarta.enterprise.concurrent.SkippedException;
import jakarta.enterprise.concurrent.Trigger;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

/**
 * H3 (PLAN.md): {@code ManagedScheduledExecutorService} — one-shot delays, fixed rate,
 * fixed delay, {@link Trigger}-based repetition (with {@link LastExecution} and
 * {@code skipRun}), the API's own {@link CronTrigger}, context capture at schedule time,
 * cancellation, shutdown, and {@link ManagedTask} listener callbacks.
 */
class HuygensManagedScheduledExecutorServiceTest {

    private static final long TIMEOUT_SECONDS = 10;

    /** A trigger that fires every {@code delayMillis}, recording the LastExecution it is given. */
    static final class FixedTrigger implements Trigger {
        private final long delayMillis;
        final List<LastExecution> seen = new CopyOnWriteArrayList<>();

        FixedTrigger(long delayMillis) {
            this.delayMillis = delayMillis;
        }

        @Override
        public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
            seen.add(lastExecutionInfo);
            return new Date(System.currentTimeMillis() + delayMillis);
        }

        @Override
        public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
            return false;
        }
    }

    private static HuygensManagedScheduledExecutorService newScheduler(RecordingThreadContextProvider provider) {
        return new HuygensManagedScheduledExecutorService(ContextCapture.of(List.of(provider)));
    }

    @Test
    void scheduleWithDelayRunsTheTaskAfterTheDelay() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var start = System.currentTimeMillis();
            var latch = new CountDownLatch(1);
            var future = scheduler.schedule(latch::countDown, 200, TimeUnit.MILLISECONDS);
            assertFalse(future.isDone(), "not done immediately");
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(System.currentTimeMillis() - start >= 150, "ran after roughly the delay");
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void scheduleCallableReturnsTheResult() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var future = scheduler.schedule(() -> "ok", 50, TimeUnit.MILLISECONDS);
            assertEquals("ok", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void scheduleAtFixedRateRepeatsUntilCancelled() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var runs = new AtomicInteger();
            var threeRuns = new CountDownLatch(3);
            var future = scheduler.scheduleAtFixedRate(() -> {
                runs.incrementAndGet();
                threeRuns.countDown();
            }, 50, 100, TimeUnit.MILLISECONDS);
            assertTrue(threeRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "repeated roughly every 100ms: " + runs.get());
            future.cancel(false);
            var afterCancel = runs.get();
            LockSupport.parkNanos(Duration.ofMillis(250).toNanos());
            assertEquals(afterCancel, runs.get(), "no run after cancel");
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void scheduleWithFixedDelayWaitsForCompletionPlusDelay() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var runTimes = new CopyOnWriteArrayList<Long>();
            var latch = new CountDownLatch(2);
            var future = scheduler.scheduleWithFixedDelay(() -> {
                runTimes.add(System.currentTimeMillis());
                // simulate a long-running task
                LockSupport.parkNanos(Duration.ofMillis(80).toNanos());
                latch.countDown();
            }, 50, 150, TimeUnit.MILLISECONDS);
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            future.cancel(false);
            assertTrue(runTimes.get(1) - runTimes.get(0) >= 200,
                    "second run starts after completion (80ms) plus the delay (150ms): " + runTimes);
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void triggerScheduleRepeatsAndPassesLastExecution() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var trigger = new FixedTrigger(80);
            var runs = new AtomicInteger();
            var latch = new CountDownLatch(2);
            var future = scheduler.schedule(() -> {
                runs.incrementAndGet();
                latch.countDown();
            }, trigger);
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            future.cancel(false);

            assertNull(trigger.seen.get(0), "the first call gets no last execution");
            var last = trigger.seen.get(1);
            assertNotNull(last, "the second call gets the last execution");
            assertNotNull(last.getRunStart(ZoneId.systemDefault()));
            assertNotNull(last.getRunEnd(ZoneId.systemDefault()));
            assertNotNull(last.getScheduledStart(ZoneId.systemDefault()));
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void theApiCronTriggerSchedules() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            // 6 fields: seconds minutes hours day-of-month month day-of-week — every second.
            var trigger = new CronTrigger("* * * * * *", ZoneId.systemDefault());
            var runs = new AtomicInteger();
            var latch = new CountDownLatch(2);
            var future = scheduler.schedule(() -> {
                runs.incrementAndGet();
                latch.countDown();
            }, trigger);
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "cron trigger fired twice");
            future.cancel(false);
            assertTrue(runs.get() >= 2);
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void scheduledTasksRunUnderTheContextCapturedAtScheduleTime() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            provider.state.set("alice");
            var future = scheduler.schedule(provider.state::get, 80, TimeUnit.MILLISECONDS);
            provider.state.set("bob");
            assertEquals("alice", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "the task runs under the context of the schedule() call");
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void scheduledTasksRunOnVirtualThreads() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var future = scheduler.schedule(() -> Thread.currentThread().isVirtual(), 50, TimeUnit.MILLISECONDS);
            assertTrue(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void aFailingOneShotCompletesExceptionally() {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var future = scheduler.schedule(() -> {
                throw new IllegalStateException("boom");
            }, 50, TimeUnit.MILLISECONDS);
            var thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(thrown.getCause() instanceof IllegalStateException);
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void aFailingRepeatingTaskSuppressesSubsequentRuns() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var runs = new AtomicInteger();
            var twoRuns = new CountDownLatch(2);
            var future = scheduler.scheduleAtFixedRate(() -> {
                twoRuns.countDown();
                if (runs.incrementAndGet() == 2) {
                    throw new IllegalStateException("boom");
                }
            }, 50, 80, TimeUnit.MILLISECONDS);
            assertTrue(twoRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            LockSupport.parkNanos(Duration.ofMillis(400).toNanos());
            assertEquals(2, runs.get(), "the exception suppressed the following runs");
            assertThrows(ExecutionException.class, () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void shutdownRejectsNewSchedules() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        scheduler.shutdownContainer();
        assertTrue(scheduler.isShutdownContainer());
        assertThrows(RejectedExecutionException.class,
                () -> scheduler.schedule(() -> {
                }, 10, TimeUnit.MILLISECONDS));
        assertTrue(scheduler.awaitTerminationContainer(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(scheduler.isTerminatedContainer());
    }

    @Test
    void managedTaskListenerIsNotifiedAndIdentityNamePropagates() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var listener = new RecordingListener();
            var task = new ManagedTask() {
                @Override
                public ManagedTaskListener getManagedTaskListener() {
                    return listener;
                }

                @Override
                public Map<String, String> getExecutionProperties() {
                    return Map.of(ManagedTask.IDENTITY_NAME, "my-task");
                }
            };
            var runnable = new Runnable() {
                @Override
                public void run() {
                    // no-op: only the ManagedTask wrapper matters for this test
                }
            };
            // a Runnable that is also a ManagedTask
            var managedRunnable = new ManagedRunnable(task, runnable);
            var future = scheduler.schedule(managedRunnable, 50, TimeUnit.MILLISECONDS);
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertEquals(List.of("submitted", "starting", "done"), listener.events);
            assertEquals("my-task", provider.lastProps.get(ManagedTask.IDENTITY_NAME),
                    "the execution properties reach the context providers");
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    /** A Runnable that also carries ManagedTask metadata. */
    static final class ManagedRunnable implements Runnable, ManagedTask {
        private final ManagedTask metadata;
        private final Runnable delegate;

        ManagedRunnable(ManagedTask metadata, Runnable delegate) {
            this.metadata = metadata;
            this.delegate = delegate;
        }

        @Override
        public void run() {
            delegate.run();
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return metadata.getManagedTaskListener();
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return metadata.getExecutionProperties();
        }
    }

    @Test
    void lastExecutionCarriesTheResult() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var trigger = new FixedTrigger(80);
            var latch = new CountDownLatch(2);
            var future = scheduler.schedule(() -> {
                latch.countDown();
                return "result";
            }, trigger);
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            future.cancel(false);
            var last = trigger.seen.get(1);
            assertNotNull(last);
            assertEquals("result", last.getResult());
            assertNull(last.getIdentityName(), "no ManagedTask, no identity name");
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void triggerReturningNullStopsTheRepetition() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var calls = new AtomicInteger();
            var trigger = new Trigger() {
                @Override
                public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
                    calls.incrementAndGet();
                    // first call (no last execution): run once soon; afterwards: never again
                    return lastExecutionInfo == null
                            ? new Date(System.currentTimeMillis() + 50) : null;
                }

                @Override
                public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
                    return false;
                }
            };
            var runs = new AtomicInteger();
            var future = scheduler.schedule(runs::incrementAndGet, trigger);
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
            assertEquals(1, runs.get(), "a null next run time ends the repetition");
            assertTrue(future.isDone());
            assertEquals(2, calls.get(), "trigger consulted twice: first run, then null");
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void delegatedExecutorServiceMethodsWork() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            assertEquals("callable", scheduler.submit(() -> "callable").get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("with-result",
                    scheduler.submit(() -> { }, "with-result").get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertNull(scheduler.submit(() -> { }).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            var all = scheduler.invokeAll(List.of(() -> "a", () -> "b"));
            assertEquals("a", all.get(0).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("b", all.get(1).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            var allTimed = scheduler.invokeAll(List.of(() -> "c"), TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("c", allTimed.get(0).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("any", scheduler.invokeAny(List.of(() -> "any")));
            assertEquals("any-timed",
                    scheduler.invokeAny(List.of(() -> "any-timed"), TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("cf", scheduler.completedFuture("cf").get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("cs", scheduler.completedStage("cs").toCompletableFuture()
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(scheduler.failedFuture(new IllegalStateException("x")).isCompletedExceptionally());
            assertTrue(scheduler.failedStage(new IllegalStateException("x")).toCompletableFuture()
                    .isCompletedExceptionally());
            assertEquals("copy", scheduler.copy(scheduler.completedFuture("copy"))
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("stage-copy", scheduler.copy(scheduler.completedStage("stage-copy"))
                    .toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertFalse(scheduler.newIncompleteFuture().isDone());
            scheduler.runAsync(() -> { }).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("supplied", scheduler.supplyAsync(() -> "supplied").get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertNotNull(scheduler.getContextService());
            scheduler.execute(() -> { });
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void aNegativePeriodIsRejected() {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> scheduler.scheduleAtFixedRate(() -> { }, 0, -1, TimeUnit.MILLISECONDS));
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void shutdownCancelsTheQueuedRepeatingTasks() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var future = scheduler.scheduleAtFixedRate(() -> { }, 10, 10, TimeUnit.SECONDS);
            scheduler.shutdownContainer();
            assertTrue(scheduler.isShutdownContainer());
            assertTrue(future.isCancelled(), "a graceful shutdown cancels the repeating tasks still queued");
            assertTrue(scheduler.awaitTerminationContainer(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(scheduler.isTerminatedContainer());
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void shutdownNowDrainsAndCancelsTheQueuedTasks() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var runs = new AtomicInteger();
            var oneShot = scheduler.schedule(runs::incrementAndGet, 10, TimeUnit.SECONDS);
            var repeating = scheduler.scheduleAtFixedRate(runs::incrementAndGet, 10, 10, TimeUnit.SECONDS);
            var drained = scheduler.shutdownNowContainer();
            assertEquals(2, drained.size(), "the queued tasks are returned");
            assertTrue(oneShot.isCancelled());
            assertTrue(repeating.isCancelled());
            assertTrue(scheduler.isShutdownContainer());
            assertEquals(0, runs.get(), "no task ever ran");
            assertTrue(scheduler.awaitTerminationContainer(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(scheduler.isTerminatedContainer());
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void getWithTimeoutExpiresOnALongDelay() {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var future = scheduler.schedule(() -> "late", 10, TimeUnit.SECONDS);
            assertThrows(TimeoutException.class, () -> future.get(100, TimeUnit.MILLISECONDS));
            assertTrue(future.cancel(false));
            assertTrue(future.isCancelled());
            assertTrue(future.isDone());
            assertThrows(CancellationException.class, future::get);
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void cancelAfterCompletionReturnsFalse() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var future = scheduler.schedule(() -> "done", 10, TimeUnit.MILLISECONDS);
            assertEquals("done", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertFalse(future.cancel(false), "a completed future cannot be cancelled");
            assertFalse(future.isCancelled());
            assertTrue(future.isDone());
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void plainGetWaitsForTheOutcome() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var future = scheduler.schedule(() -> "plain", 10, TimeUnit.MILLISECONDS);
            assertEquals("plain", future.get());
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void aTriggerReturningNullFirstRunNeverRunsTheTask() {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var runs = new AtomicInteger();
            var future = scheduler.schedule(runs::incrementAndGet, new Trigger() {
                @Override
                public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
                    return null;
                }

                @Override
                public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
                    return false;
                }
            });
            assertTrue(future.isDone(), "a null first run time completes the future at once");
            assertEquals(0, runs.get());
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void skipRunSuppressesEveryRunIncludingTheFirst() {
        // spec javadoc of Trigger.skipRun: the lastExecution argument "will be null if the
        // task has not yet run" — the trigger is consulted before the first run too, and
        // once a run is skipped the future's result throws SkippedException
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var runs = new AtomicInteger();
            var future = scheduler.schedule(runs::incrementAndGet, new Trigger() {
                @Override
                public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
                    return new Date(System.currentTimeMillis() + 50);
                }

                @Override
                public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
                    return true;
                }
            });
            assertThrows(SkippedException.class, () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "once a run is skipped the future's result throws SkippedException");
            LockSupport.parkNanos(Duration.ofMillis(400).toNanos());
            assertEquals(0, runs.get(), "every run is skipped, the first one included");
            future.cancel(false);
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void shutdownDuringARunCompletesTheRepeatingTask() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var future = scheduler.scheduleWithFixedDelay(() -> {
                started.countDown();
                try {
                    release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }, 10, 50, TimeUnit.MILLISECONDS);
            assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            scheduler.shutdownContainer();
            release.countDown();
            LockSupport.parkNanos(Duration.ofMillis(150).toNanos());
            assertTrue(future.isDone(), "the run in flight is not rescheduled after shutdown");
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void shutdownDuringATriggerRunCompletesTheTask() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var future = scheduler.schedule(() -> {
                started.countDown();
                try {
                    release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }, new FixedTrigger(50));
            assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            scheduler.shutdownContainer();
            release.countDown();
            LockSupport.parkNanos(Duration.ofMillis(150).toNanos());
            assertTrue(future.isDone(), "the trigger task in flight is not rescheduled after shutdown");
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void aFailingManagedTaskNotifiesTheListener() {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var listener = new RecordingListener();
            var failure = new IllegalStateException("boom");
            var failing = new ManagedRunnable(new ListenerTask(listener), () -> {
                throw failure;
            });
            var future = scheduler.schedule(failing, 10, TimeUnit.MILLISECONDS);
            assertThrows(ExecutionException.class, () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(List.of("submitted", "starting", "done"), listener.events);
            assertSame(failure, listener.lastFailure,
                    "taskDone carries the task's failure (spec javadoc of ManagedTaskListener)");
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void cancellingAManagedTaskNotifiesTheListener() {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var listener = new RecordingListener();
            var managed = new ManagedRunnable(new ListenerTask(listener), () -> { });
            var future = scheduler.schedule(managed, 10, TimeUnit.SECONDS);
            assertTrue(future.cancel(false));
            assertEquals(List.of("submitted", "aborted", "done"), listener.events);
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void delayAndCompareToReflectTheSchedule() {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            var soon = scheduler.schedule(() -> { }, 60, TimeUnit.MILLISECONDS);
            var later = scheduler.schedule(() -> { }, 10, TimeUnit.SECONDS);
            assertTrue(soon.getDelay(TimeUnit.MILLISECONDS) <= 60);
            assertTrue(later.getDelay(TimeUnit.MILLISECONDS) > 60);
            assertTrue(soon.compareTo(later) < 0);
            assertTrue(later.compareTo(soon) > 0);
            soon.cancel(false);
            later.cancel(false);
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    /** A {@link ManagedTaskListener} that records its callbacks in order. */
    static final class RecordingListener implements ManagedTaskListener {
        final List<String> events = new CopyOnWriteArrayList<>();
        volatile Throwable lastFailure;

        @Override
        public void taskSubmitted(java.util.concurrent.Future<?> future,
                jakarta.enterprise.concurrent.ManagedExecutorService executor, Object task) {
            events.add("submitted");
        }

        @Override
        public void taskStarting(java.util.concurrent.Future<?> future,
                jakarta.enterprise.concurrent.ManagedExecutorService executor, Object task) {
            events.add("starting");
        }

        @Override
        public void taskDone(java.util.concurrent.Future<?> future,
                jakarta.enterprise.concurrent.ManagedExecutorService executor, Object task, Throwable ex) {
            lastFailure = ex;
            events.add("done");
        }

        @Override
        public void taskAborted(java.util.concurrent.Future<?> future,
                jakarta.enterprise.concurrent.ManagedExecutorService executor, Object task, Throwable ex) {
            events.add("aborted");
        }
    }

    /** A {@link ManagedTask} that only carries a listener, without execution properties. */
    @Test
    void lifecycleMethodsThrowIllegalStateExceptionToApplications() {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        try {
            assertThrows(IllegalStateException.class, scheduler::shutdown,
                    "the application server manages the lifecycle (Concurrency 3.1, MSES provider requirements)");
            assertThrows(IllegalStateException.class, scheduler::shutdownNow);
            assertThrows(IllegalStateException.class, scheduler::isShutdown);
            assertThrows(IllegalStateException.class, scheduler::isTerminated);
            assertThrows(IllegalStateException.class, () -> scheduler.awaitTermination(1, TimeUnit.SECONDS));
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void theTriggerIsConsultedAfterEachRunWithThatRunsLastExecution() throws Exception {
        // mirrors the TCK LogicDrivenTrigger: the first consultation (no last execution)
        // runs the task now, the second checks the first run's result and schedules one
        // more run, the third stops the task — the counter must reach exactly 2
        var counter = new AtomicInteger();
        var consultedResults = new CopyOnWriteArrayList<Object>();
        var trigger = new Trigger() {
            private boolean stop;

            @Override
            public Date getNextRunTime(LastExecution lastExecution, Date taskScheduledTime) {
                if (lastExecution == null) {
                    return new Date();
                }
                if (stop) {
                    return null;
                }
                consultedResults.add(lastExecution.getResult());
                stop = true;
                return new Date(System.currentTimeMillis() + 50);
            }

            @Override
            public boolean skipRun(LastExecution lastExecution, Date scheduledRunTime) {
                return false;
            }
        };
        var scheduler = newScheduler(new RecordingThreadContextProvider());
        try {
            var future = scheduler.schedule(() -> {
                counter.incrementAndGet();
                return counter.get();
            }, trigger);
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } finally {
            scheduler.shutdownNowContainer();
        }
        assertEquals(2, counter.get(), "the task runs exactly twice");
        assertEquals(List.of(1), consultedResults,
                "the trigger is consulted once, with the first run's result");
    }

    @Test
    void aSkippedRunMakesTheFutureThrowSkippedException() {
        // mirrors the TCK OnceTriggerDelaySkip: skipRun always says skip; the spec javadoc
        // of Trigger.skipRun makes the future's result throw SkippedException once skipped,
        // directly from get(), even while the task is rescheduled
        var trigger = new Trigger() {
            @Override
            public Date getNextRunTime(LastExecution lastExecution, Date taskScheduledTime) {
                return lastExecution == null ? new Date(System.currentTimeMillis() + 50) : null;
            }

            @Override
            public boolean skipRun(LastExecution lastExecution, Date scheduledRunTime) {
                return true;
            }
        };
        var scheduler = newScheduler(new RecordingThreadContextProvider());
        try {
            var future = scheduler.schedule((java.util.concurrent.Callable<String>) () -> "ran", trigger);
            assertThrows(SkippedException.class, () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "a skipped run makes get() throw SkippedException directly");
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    @Test
    void anUncheckedExceptionFromSkipRunBecomesTheCauseOfTheSkippedException() {
        // spec javadoc of Trigger.skipRun: "Unchecked exceptions will be wrapped in a
        // SkippedException" — the cause carries the trigger's exception
        var boom = new IllegalStateException("boom");
        var trigger = new Trigger() {
            @Override
            public Date getNextRunTime(LastExecution lastExecution, Date taskScheduledTime) {
                return new Date(System.currentTimeMillis() + 50);
            }

            @Override
            public boolean skipRun(LastExecution lastExecution, Date scheduledRunTime) {
                throw boom;
            }
        };
        var scheduler = newScheduler(new RecordingThreadContextProvider());
        try {
            var future = scheduler.schedule((java.util.concurrent.Callable<String>) () -> "ran", trigger);
            var thrown = assertThrows(SkippedException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertSame(boom, thrown.getCause(), "the trigger's unchecked exception is the cause");
        } finally {
            scheduler.shutdownNowContainer();
        }
    }

    static final class ListenerTask implements ManagedTask {
        private final ManagedTaskListener listener;

        ListenerTask(ManagedTaskListener listener) {
            this.listener = listener;
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return listener;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return Map.of();
        }
    }
}
