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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.CronTrigger;
import jakarta.enterprise.concurrent.LastExecution;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import jakarta.enterprise.concurrent.Trigger;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
        try (var scheduler = newScheduler(provider)) {
            var start = System.currentTimeMillis();
            var latch = new CountDownLatch(1);
            var future = scheduler.schedule(latch::countDown, 200, TimeUnit.MILLISECONDS);
            assertFalse(future.isDone(), "not done immediately");
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(System.currentTimeMillis() - start >= 150, "ran after roughly the delay");
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    @Test
    void scheduleCallableReturnsTheResult() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
            var future = scheduler.schedule(() -> "ok", 50, TimeUnit.MILLISECONDS);
            assertEquals("ok", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void scheduleAtFixedRateRepeatsUntilCancelled() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
            var runs = new AtomicInteger();
            var future = scheduler.scheduleAtFixedRate(runs::incrementAndGet, 50, 100, TimeUnit.MILLISECONDS);
            Thread.sleep(450);
            assertTrue(runs.get() >= 3, "repeated roughly every 100ms: " + runs.get());
            future.cancel(false);
            var afterCancel = runs.get();
            Thread.sleep(250);
            assertEquals(afterCancel, runs.get(), "no run after cancel");
        }
    }

    @Test
    void scheduleWithFixedDelayWaitsForCompletionPlusDelay() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
            var runTimes = new CopyOnWriteArrayList<Long>();
            var latch = new CountDownLatch(2);
            var future = scheduler.scheduleWithFixedDelay(() -> {
                runTimes.add(System.currentTimeMillis());
                try {
                    Thread.sleep(80);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                latch.countDown();
            }, 50, 150, TimeUnit.MILLISECONDS);
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            future.cancel(false);
            assertTrue(runTimes.get(1) - runTimes.get(0) >= 200,
                    "second run starts after completion (80ms) plus the delay (150ms): " + runTimes);
        }
    }

    @Test
    void triggerScheduleRepeatsAndPassesLastExecution() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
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
        }
    }

    @Test
    void theApiCronTriggerSchedules() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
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
        }
    }

    @Test
    void scheduledTasksRunUnderTheContextCapturedAtScheduleTime() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
            provider.state.set("alice");
            var future = scheduler.schedule(() -> provider.state.get(), 80, TimeUnit.MILLISECONDS);
            provider.state.set("bob");
            assertEquals("alice", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "the task runs under the context of the schedule() call");
        }
    }

    @Test
    void scheduledTasksRunOnVirtualThreads() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
            var future = scheduler.schedule(() -> Thread.currentThread().isVirtual(), 50, TimeUnit.MILLISECONDS);
            assertTrue(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void aFailingOneShotCompletesExceptionally() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
            var future = scheduler.schedule(() -> {
                throw new IllegalStateException("boom");
            }, 50, TimeUnit.MILLISECONDS);
            var thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(thrown.getCause() instanceof IllegalStateException);
        }
    }

    @Test
    void aFailingRepeatingTaskSuppressesSubsequentRuns() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
            var runs = new AtomicInteger();
            var future = scheduler.scheduleAtFixedRate(() -> {
                if (runs.incrementAndGet() == 2) {
                    throw new IllegalStateException("boom");
                }
            }, 50, 80, TimeUnit.MILLISECONDS);
            Thread.sleep(400);
            assertEquals(2, runs.get(), "the exception suppressed the following runs");
            assertThrows(ExecutionException.class, () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void shutdownRejectsNewSchedules() throws Exception {
        var provider = new RecordingThreadContextProvider();
        var scheduler = newScheduler(provider);
        scheduler.shutdown();
        assertTrue(scheduler.isShutdown());
        assertThrows(RejectedExecutionException.class,
                () -> scheduler.schedule(() -> {
                }, 10, TimeUnit.MILLISECONDS));
        assertTrue(scheduler.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        scheduler.close();
    }

    @Test
    void managedTaskListenerIsNotifiedAndIdentityNamePropagates() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
            var events = new CopyOnWriteArrayList<String>();
            var listener = new ManagedTaskListener() {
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
                    events.add("done");
                }

                @Override
                public void taskAborted(java.util.concurrent.Future<?> future,
                        jakarta.enterprise.concurrent.ManagedExecutorService executor, Object task, Throwable ex) {
                    events.add("aborted");
                }
            };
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
                }
            };
            // a Runnable that is also a ManagedTask
            var managedRunnable = new ManagedRunnable(task, runnable);
            var future = scheduler.schedule(managedRunnable, 50, TimeUnit.MILLISECONDS);
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertEquals(List.of("submitted", "starting", "done"), events);
            assertEquals("my-task", provider.lastProps.get(ManagedTask.IDENTITY_NAME),
                    "the execution properties reach the context providers");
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
        try (var scheduler = newScheduler(provider)) {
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
        }
    }

    @Test
    void triggerReturningNullStopsTheRepetition() throws Exception {
        var provider = new RecordingThreadContextProvider();
        try (var scheduler = newScheduler(provider)) {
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
            Thread.sleep(200);
            assertEquals(1, runs.get(), "a null next run time ends the repetition");
            assertTrue(future.isDone());
            assertEquals(2, calls.get(), "trigger consulted twice: first run, then null");
        }
    }
}
