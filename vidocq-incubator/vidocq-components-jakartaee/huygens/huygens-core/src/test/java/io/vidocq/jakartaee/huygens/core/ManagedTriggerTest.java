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
package io.vidocq.jakartaee.huygens.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.CronTrigger;
import jakarta.enterprise.concurrent.LastExecution;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.SkippedException;
import jakarta.enterprise.concurrent.Trigger;
import jakarta.enterprise.concurrent.ZonedTrigger;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The trigger-based tasks of the managed scheduled executor service of {@link Huygens}:
 * {@code schedule(Runnable, Trigger)} and {@code schedule(Callable, Trigger)}. The trigger
 * decides when the task runs; {@code getNextRunTime} returning {@code null} ends the
 * series, a run that throws does not end it, and {@code get()} waits for the run current
 * or next at the moment of the call.
 */
class ManagedTriggerTest {

    private static final long TIMEOUT_SECONDS = 10;

    private static ManagedScheduledExecutorService executor() {
        return Huygens.managedScheduledExecutorService("trigger", ExecutorSettings.defaults(), null);
    }

    @Test
    @Timeout(30)
    void getAfterTheSeriesEndedReportsTheFailureOfTheLastRun() throws Exception {
        ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("trigger-last-failure",
                ExecutorSettings.defaults(), Huygens.contextService(ContextServiceSettings.defaults()));
        try {
            IllegalStateException cause = new IllegalStateException("boom");
            CountDownLatch ended = new CountDownLatch(1);
            Trigger once = new Trigger() {
                @Override
                public Date getNextRunTime(LastExecution last,
                        Date scheduledAt) {
                    if (last == null) {
                        return new Date();
                    }
                    ended.countDown();
                    return null;
                }

                @Override
                public boolean skipRun(LastExecution last, Date due) {
                    return false;
                }
            };
            ScheduledFuture<?> future = executor.schedule((Runnable) () -> {
                throw cause;
            }, once);
            assertTrue(ended.await(10, TimeUnit.SECONDS));
            while (!future.isDone()) {
                Thread.onSpinWait();
            }

            ExecutionException thrown = assertThrows(
                    ExecutionException.class, future::get);

            assertSame(cause, thrown.getCause());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void threeInstantsThenNullEndsTheSeries() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            List<Date> instants = List.of(
                    new Date(now + 100),
                    new Date(now + 200),
                    new Date(now + 300));
            ListTrigger trigger = new ListTrigger(instants);
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch threeRuns = new CountDownLatch(3);
            ScheduledFuture<?> future = executor.schedule(() -> {
                runs.incrementAndGet();
                threeRuns.countDown();
            }, trigger);
            assertTrue(threeRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than three runs");
            // Wait for the series to end (getNextRunTime returns null after the third run).
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            while (!future.isDone() && System.nanoTime() < deadline) {
                awaitQuietly(10);
            }
            assertTrue(future.isDone(), "the series did not end");
            assertEquals(3, runs.get());
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS); // returns null, no exception
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void nullFirstAnswerGivesADoneFuture() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            Trigger trigger = new ListTrigger(List.of());
            AtomicInteger runs = new AtomicInteger();
            ScheduledFuture<?> future = executor.schedule(runs::incrementAndGet, trigger);
            assertTrue(future.isDone(), "the future should be done immediately");
            assertEquals(0, runs.get(), "the task ran although the trigger returned null");
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS); // returns null
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void lastExecutionValuesOnTheSecondCall() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            List<Date> instants = List.of(
                    new Date(now + 100),
                    new Date(now + 200));
            ListTrigger trigger = new ListTrigger(instants);
            CountDownLatch twoRuns = new CountDownLatch(2);
            ScheduledFuture<?> future = executor.schedule((Callable<Void>) () -> {
                twoRuns.countDown();
                return null;
            }, trigger);
            assertTrue(twoRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than two runs");
            // Wait for the third getNextRunTime call, the one that ends the series.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            while (trigger.lastExecutions.size() < 3 && System.nanoTime() < deadline) {
                awaitQuietly(10);
            }
            assertEquals(3, trigger.lastExecutions.size(), "expected one getNextRunTime call more than runs");
            LastExecution first = trigger.lastExecutions.get(0);
            assertNull(first, "the first call should have a null LastExecution");
            LastExecution second = trigger.lastExecutions.get(1);
            assertNotNull(second, "the second call should have a LastExecution");
            // The last execution is the first run: scheduled start is the first instant,
            // run start and run end are around it, and the result is null (Runnable).
            assertEquals(instants.get(0), second.getScheduledStart());
            assertNotNull(second.getRunStart(), "run start should not be null");
            assertNotNull(second.getRunEnd(), "run end should not be null");
            assertNull(second.getResult(), "a Runnable has a null result");
            // getRunStart is never before the scheduled start.
            assertTrue(!second.getRunStart().before(second.getScheduledStart()),
                    "run start is before the scheduled start");
            // The ZoneId variants.
            ZoneId zone = ZoneId.of("UTC");
            assertEquals(second.getScheduledStart().toInstant(), second.getScheduledStart(zone).toInstant());
            assertEquals(second.getRunStart().toInstant(), second.getRunStart(zone).toInstant());
            assertEquals(second.getRunEnd().toInstant(), second.getRunEnd(zone).toInstant());
            future.cancel(false);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void perRunGetReturnsEachRunResult() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            List<Date> instants = List.of(
                    new Date(now + 500),
                    new Date(now + 1000),
                    new Date(now + 1500));
            ListTrigger trigger = new ListTrigger(instants);
            AtomicInteger counter = new AtomicInteger();
            ScheduledFuture<String> future = executor.schedule(
                    (Callable<String>) () -> "result-" + counter.incrementAndGet(), trigger);
            assertEquals("result-1", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("result-2", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("result-3", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // The series ends: get() returns the last result.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            while (!future.isDone() && System.nanoTime() < deadline) {
                awaitQuietly(10);
            }
            assertTrue(future.isDone());
            assertEquals("result-3", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void aFailureDoesNotEndTheSeries() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            List<Date> instants = List.of(
                    new Date(now + 100),
                    new Date(now + 200));
            ListTrigger trigger = new ListTrigger(instants);
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch secondRun = new CountDownLatch(1);
            ScheduledFuture<String> future = executor.schedule((Callable<String>) () -> {
                if (runs.incrementAndGet() == 1) {
                    throw new IllegalStateException("boom");
                }
                secondRun.countDown();
                return "second";
            }, trigger);
            // The first get() waits for the first run, which fails.
            ExecutionException thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, thrown.getCause());
            assertEquals("boom", thrown.getCause().getMessage());
            // The second run still happens.
            assertTrue(secondRun.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the second run did not happen");
            assertEquals("second", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cronTriggerRunsTwiceOnDistinctSeconds() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            CronTrigger trigger = new CronTrigger("* * * * * *", ZoneId.of("UTC"));
            List<Long> runTimes = new CopyOnWriteArrayList<>();
            CountDownLatch twoRuns = new CountDownLatch(2);
            ScheduledFuture<?> future = executor.schedule(() -> {
                runTimes.add(System.currentTimeMillis());
                twoRuns.countDown();
            }, trigger);
            assertTrue(twoRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than two runs");
            future.cancel(false);
            assertEquals(2, runTimes.size());
            long firstSecond = runTimes.get(0) / 1000;
            long secondSecond = runTimes.get(1) / 1000;
            assertTrue(secondSecond > firstSecond,
                    "the two runs happened in the same second: " + runTimes);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void zonedTrigger() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            ZoneId zone = ZoneId.of("UTC");
            long now = System.currentTimeMillis();
            ZonedDateTime first = ZonedDateTime.ofInstant(
                    java.time.Instant.ofEpochMilli(now + 100), zone);
            ZonedDateTime second = ZonedDateTime.ofInstant(
                    java.time.Instant.ofEpochMilli(now + 200), zone);
            TestZonedTrigger trigger = new TestZonedTrigger(zone, List.of(first, second));
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch twoRuns = new CountDownLatch(2);
            ScheduledFuture<?> future = executor.schedule(() -> {
                runs.incrementAndGet();
                twoRuns.countDown();
            }, trigger);
            assertTrue(twoRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than two runs");
            future.cancel(false);
            assertEquals(2, runs.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void skipOnceThenRun() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            List<Date> instants = List.of(
                    new Date(now + 100),
                    new Date(now + 200));
            SkipTrigger trigger = new SkipTrigger(instants, 1);
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch runHappened = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.schedule(() -> {
                runs.incrementAndGet();
                runHappened.countDown();
            }, trigger);
            // The first get() waits for the first (skipped) run and throws SkippedException.
            assertThrows(SkippedException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // The second run happens.
            assertTrue(runHappened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the second run did not happen");
            assertEquals(1, runs.get(), "the skipped run should not have counted");
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS); // the second run's result (null)
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void skipRunThrowing() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            List<Date> instants = List.of(
                    new Date(now + 100),
                    new Date(now + 200));
            ThrowingSkipTrigger trigger = new ThrowingSkipTrigger(instants);
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch runHappened = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.schedule(() -> {
                runs.incrementAndGet();
                runHappened.countDown();
            }, trigger);
            // The first get() waits for the first run whose skipRun threw.
            SkippedException skipped = assertThrows(SkippedException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, skipped.getCause());
            assertEquals("skip failure", skipped.getCause().getMessage());
            // The second run happens (skipRun returns false the second time).
            assertTrue(runHappened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the second run did not happen");
            assertEquals(1, runs.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void getNextRunTimeThrowingEndsTheSeries() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            ThrowingGetNextRunTimeTrigger trigger = new ThrowingGetNextRunTimeTrigger();
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch firstRun = new CountDownLatch(1);
            ScheduledFuture<String> future = executor.schedule((Callable<String>) () -> {
                runs.incrementAndGet();
                firstRun.countDown();
                return "first";
            }, trigger);
            assertEquals("first", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(firstRun.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // getNextRunTime throws after the first run: the series ends exceptionally.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            while (!future.isDone() && System.nanoTime() < deadline) {
                awaitQuietly(10);
            }
            assertTrue(future.isDone(), "the series did not end");
            assertEquals(1, runs.get(), "no run should have started after the trigger failure");
            ExecutionException thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, thrown.getCause());
            assertEquals("trigger failure", thrown.getCause().getMessage());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void getReturnsRecentRunNotTheFirst() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            List<Date> instants = List.of(
                    new Date(now + 100),
                    new Date(now + 200),
                    new Date(now + 300),
                    new Date(now + 400));
            ListTrigger trigger = new ListTrigger(instants);
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch threeRuns = new CountDownLatch(3);
            ScheduledFuture<String> future = executor.schedule((Callable<String>) () -> {
                int n = counter.incrementAndGet();
                if (n <= 3) {
                    threeRuns.countDown();
                }
                return "result-" + n;
            }, trigger);
            // Wait for the first three runs to complete.
            assertTrue(threeRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than three runs");
            // get() waits for the run current or next at the moment of the call: the third one
            // while it is still ending, else the fourth. Never an older outcome.
            String recent = future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(recent.equals("result-3") || recent.equals("result-4"), "not a recent run: " + recent);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void twoWaitersGetTheSameRunResult() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            // The first run is one second away: both waiter threads have time to read
            // the current run outcome and block on it before the run completes.
            long now = System.currentTimeMillis();
            ListTrigger trigger = new ListTrigger(List.of(
                    new Date(now + 1000),
                    new Date(now + 2000)));
            AtomicInteger counter = new AtomicInteger();
            ScheduledFuture<String> future = executor.schedule((Callable<String>) () ->
                    "result-" + counter.incrementAndGet(), trigger);

            CountDownLatch bothWaiting = new CountDownLatch(2);
            CountDownLatch bothDone = new CountDownLatch(2);
            List<String> results = new CopyOnWriteArrayList<>();
            Runnable waiter = () -> {
                bothWaiting.countDown();
                try {
                    results.add(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                } catch (Exception e) {
                    results.add("ERROR: " + e.getClass().getSimpleName());
                } finally {
                    bothDone.countDown();
                }
            };
            new Thread(waiter).start();
            new Thread(waiter).start();
            assertTrue(bothWaiting.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "waiters did not start");
            // Both threads are waiting on the outcome of the first run: they must both
            // receive its result, not one getting the first and the other the second.
            assertTrue(bothDone.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "waiters did not finish");
            assertEquals(2, results.size());
            assertEquals("result-1", results.get(0));
            assertEquals("result-1", results.get(1));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void getFromBoundedTaskDoesNotDeadlock() throws Exception {
        ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService(
                "bounded", new ExecutorSettings(false, 1), null);
        try {
            long now = System.currentTimeMillis();
            ListTrigger trigger = new ListTrigger(List.of(new Date(now + 100)));
            // The outer task holds the only permit of the bound and waits in get() on the
            // trigger future. The trigger run takes no permit: it submits a nested task that
            // needs one. The get() must release the permit while waiting, otherwise the
            // nested task can never run and both block forever.
            Future<String> outer = executor.submit((Callable<String>) () -> {
                ScheduledFuture<String> inner = executor.schedule((Callable<String>) () ->
                        executor.submit((Callable<String>) () -> "nested").get(), trigger);
                return inner.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            });
            assertEquals("nested", outer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void alwaysSkippingTriggerDoesNotBlockOtherTasks() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            CountDownLatch skipMayProceed = new CountDownLatch(1);
            Trigger skipping = new Trigger() {
                @Override
                public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
                    return new Date(System.currentTimeMillis() + 50);
                }

                @Override
                public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
                    try {
                        skipMayProceed.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return true;
                }
            };
            ScheduledFuture<?> skipped = executor.schedule(() -> {
            }, skipping);

            // A one-shot task on the same executor must run even though the trigger is
            // stuck in skipRun: the skip decision must not run on the single timer thread.
            CountDownLatch oneShotRan = new CountDownLatch(1);
            executor.schedule(() -> oneShotRan.countDown(), 100, TimeUnit.MILLISECONDS);
            assertTrue(oneShotRan.await(5, TimeUnit.SECONDS), "the one-shot task did not run");

            skipped.cancel(false);
            skipMayProceed.countDown();
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cancelUnblocksWaitingGet() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            Trigger trigger = new Trigger() {
                @Override
                public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
                    return new Date(System.currentTimeMillis() + 60_000);
                }

                @Override
                public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
                    return false;
                }
            };
            ScheduledFuture<String> future = executor.schedule((Callable<String>) () -> "never", trigger);

            CountDownLatch waiting = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread waiter = new Thread(() -> {
                waiting.countDown();
                try {
                    future.get();
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    done.countDown();
                }
            });
            waiter.start();
            assertTrue(waiting.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "waiter did not start");

            // Cancel the future: the get() waiting on the next run must be unblocked
            // with a CancellationException.
            future.cancel(false);
            assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "get() was not unblocked by cancel");
            assertInstanceOf(CancellationException.class, error.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cronTriggerSurvivesASkippedRun() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            // A CronTrigger that skips the first run, then lets the runs happen.
            // The skip must not kill the series: the LastExecution of the skipped
            // run carries non-null runStart/runEnd, so CronTrigger.getNextRunTime
            // can dereference getRunEnd.
            CronTrigger trigger = new CronTrigger("* * * * * *", ZoneId.of("UTC")) {
                private final AtomicInteger skipCalls = new AtomicInteger();

                @Override
                public boolean skipRun(LastExecution lastExecutionInfo, ZonedDateTime scheduledRunTime) {
                    return skipCalls.getAndIncrement() == 0;
                }
            };
            CountDownLatch runHappened = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.schedule(runHappened::countDown, trigger);
            // The first run is skipped: get() throws SkippedException.
            assertThrows(SkippedException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // The second run happens: the series survived the skip.
            assertTrue(runHappened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "the task did not run after the skipped run");
            future.cancel(false);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void getInTaskDoneReturnsTheRunResult() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            ListTrigger trigger = new ListTrigger(List.of(new Date(now + 100)));
            AtomicReference<Object> getResult = new AtomicReference<>();
            AtomicReference<Throwable> getError = new AtomicReference<>();
            CountDownLatch doneCalled = new CountDownLatch(1);
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener() {
                        @Override
                        public void taskDone(Future<?> future, jakarta.enterprise.concurrent.ManagedExecutorService executor,
                                Object task, Throwable exception) {
                            super.taskDone(future, executor, task, exception);
                            try {
                                getResult.set(((ScheduledFuture<?>) future).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                            } catch (Throwable t) {
                                getError.set(t);
                            } finally {
                                doneCalled.countDown();
                            }
                        }
                    };
            ScheduledFuture<String> future = executor.schedule(
                    new ManagedScheduledListenerTest.TestCallable("result", listener), trigger);
            assertEquals("result", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(doneCalled.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "taskDone was not called");
            assertNull(getError.get(), "get() in taskDone threw: " + getError.get());
            assertEquals("result", getResult.get(), "get() in taskDone returned the wrong result");
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void getInTaskAbortedOfASkipThrowsSkipped() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            List<Date> instants = List.of(new Date(now + 100), new Date(now + 200));
            SkipTrigger trigger = new SkipTrigger(instants, 1);
            AtomicReference<Throwable> getError = new AtomicReference<>();
            CountDownLatch abortedCalled = new CountDownLatch(1);
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener() {
                        @Override
                        public void taskAborted(Future<?> future, jakarta.enterprise.concurrent.ManagedExecutorService executor,
                                Object task, Throwable exception) {
                            super.taskAborted(future, executor, task, exception);
                            try {
                                ((ScheduledFuture<?>) future).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                            } catch (Throwable t) {
                                getError.set(t);
                            } finally {
                                abortedCalled.countDown();
                            }
                        }
                    };
            ScheduledFuture<?> future = executor.schedule(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                    }, listener), trigger);
            assertTrue(abortedCalled.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "taskAborted was not called");
            assertInstanceOf(SkippedException.class, getError.get(),
                    "get() in taskAborted should throw SkippedException, got: " + getError.get());
            future.cancel(false);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void taskSubmittedFiredExactlyOnceBeforeEachRun() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            ListTrigger trigger = new ListTrigger(List.of(
                    new Date(now + 100), new Date(now + 200)));
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener();
            CountDownLatch twoRuns = new CountDownLatch(2);
            ScheduledFuture<?> future = executor.schedule(
                    new ManagedScheduledListenerTest.TestRunnable(twoRuns::countDown, listener), trigger);
            assertTrue(twoRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than two runs");
            // Wait for the second getNextRunTime call (the series ends after the second run).
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            while (!future.isDone() && System.nanoTime() < deadline) {
                awaitQuietly(10);
            }
            // Exactly: submitted, starting, done, submitted, starting, done.
            // No duplicate submitted before the first run.
            assertEquals(List.of("submitted", "starting", "done:null", "submitted", "starting", "done:null"),
                    listener.events);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void nullFirstGetNextRunTimeFiresSubmittedThenDone() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            Trigger trigger = new ListTrigger(List.of());
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener();
            ScheduledFuture<?> future = executor.schedule(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                    }, listener), trigger);
            assertTrue(future.isDone(), "the future should be done immediately");
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "done:null"), listener.events);
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS); // returns null
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void throwingFirstGetNextRunTimeFiresSubmittedAbortedThenDone() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            Trigger trigger = new Trigger() {
                @Override
                public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
                    throw new IllegalStateException("trigger failure");
                }

                @Override
                public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
                    return false;
                }
            };
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener();
            ScheduledFuture<?> future = executor.schedule(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                    }, listener), trigger);
            assertTrue(future.isDone(), "the future should be done immediately");
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "aborted:IllegalStateException", "done:IllegalStateException"),
                    listener.events);
            ExecutionException thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, thrown.getCause());
            assertEquals("trigger failure", thrown.getCause().getMessage());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cancelFromTaskStartingStopsTheRun() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            ListTrigger trigger = new ListTrigger(List.of(new Date(now + 100)));
            AtomicInteger runs = new AtomicInteger();
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener() {
                        @Override
                        public void taskStarting(Future<?> future, jakarta.enterprise.concurrent.ManagedExecutorService executor,
                                Object task) {
                            super.taskStarting(future, executor, task);
                            future.cancel(false);
                        }
                    };
            CountDownLatch taskRan = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.schedule(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                        runs.incrementAndGet();
                        taskRan.countDown();
                    }, listener), trigger);
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertTrue(future.isCancelled());
            // Let the run thread get past the cancellation: the task must not have run.
            assertFalse(taskRan.await(200, TimeUnit.MILLISECONDS),
                    "the task ran although cancelled during taskStarting");
            assertEquals(0, runs.get(), "the task ran although cancelled during taskStarting");
            assertEquals(List.of("submitted", "starting", "aborted:CancellationException",
                    "done:CancellationException"), listener.events);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cancelFromTaskDoneFiresAbortedThenDone() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            long now = System.currentTimeMillis();
            ListTrigger trigger = new ListTrigger(List.of(new Date(now + 100)));
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch cancelDone = new CountDownLatch(1);
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener() {
                        @Override
                        public void taskDone(Future<?> future, jakarta.enterprise.concurrent.ManagedExecutorService executor,
                                Object task, Throwable exception) {
                            super.taskDone(future, executor, task, exception);
                            if (exception == null) {
                                // Cancel between the end of the run and the re-arm of the next one.
                                future.cancel(false);
                            } else {
                                cancelDone.countDown();
                            }
                        }
                    };
            ScheduledFuture<?> future = executor.schedule(
                    new ManagedScheduledListenerTest.TestRunnable(runs::incrementAndGet, listener), trigger);
            assertTrue(cancelDone.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "the cancellation did not fire taskAborted then taskDone");
            assertTrue(future.isCancelled());
            assertEquals(1, runs.get());
            assertEquals(List.of("submitted", "starting", "done:null", "aborted:CancellationException",
                    "done:CancellationException"), listener.events);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cancelFromTaskSubmittedDoesNotConsultTheTrigger() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            AtomicInteger nextRunTimeCalls = new AtomicInteger();
            Trigger trigger = new Trigger() {
                @Override
                public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
                    nextRunTimeCalls.incrementAndGet();
                    return new Date(System.currentTimeMillis() + 100);
                }

                @Override
                public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
                    return false;
                }
            };
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener() {
                        @Override
                        public void taskSubmitted(Future<?> future, jakarta.enterprise.concurrent.ManagedExecutorService executor,
                                Object task) {
                            super.taskSubmitted(future, executor, task);
                            future.cancel(false);
                        }
                    };
            ScheduledFuture<?> future = executor.schedule(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                    }, listener), trigger);
            assertTrue(future.isCancelled());
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "aborted:CancellationException", "done:CancellationException"),
                    listener.events);
            // Cancelled during the submission notification: the trigger is not consulted.
            assertEquals(0, nextRunTimeCalls.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    /** A trigger that returns the given instants in order, then null. */
    static class ListTrigger implements Trigger {
        private final List<Date> instants;
        private final AtomicInteger index = new AtomicInteger();
        final List<LastExecution> lastExecutions = new CopyOnWriteArrayList<>();

        ListTrigger(List<Date> instants) {
            this.instants = instants;
        }

        @Override
        public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
            lastExecutions.add(lastExecutionInfo);
            int i = index.getAndIncrement();
            return i < instants.size() ? instants.get(i) : null;
        }

        @Override
        public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
            return false;
        }
    }

    /** A trigger that skips the first {@code skipCount} runs. */
    static class SkipTrigger implements Trigger {
        private final List<Date> instants;
        private final int skipCount;
        private final AtomicInteger index = new AtomicInteger();
        private final AtomicInteger skips = new AtomicInteger();

        SkipTrigger(List<Date> instants, int skipCount) {
            this.instants = instants;
            this.skipCount = skipCount;
        }

        @Override
        public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
            int i = index.getAndIncrement();
            return i < instants.size() ? instants.get(i) : null;
        }

        @Override
        public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
            return skips.getAndIncrement() < skipCount;
        }
    }

    /** A trigger whose skipRun throws on the first call, then returns false. */
    static class ThrowingSkipTrigger implements Trigger {
        private final List<Date> instants;
        private final AtomicInteger index = new AtomicInteger();
        private final AtomicInteger skipCalls = new AtomicInteger();

        ThrowingSkipTrigger(List<Date> instants) {
            this.instants = instants;
        }

        @Override
        public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
            int i = index.getAndIncrement();
            return i < instants.size() ? instants.get(i) : null;
        }

        @Override
        public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
            if (skipCalls.getAndIncrement() == 0) {
                throw new IllegalStateException("skip failure");
            }
            return false;
        }
    }

    /** A trigger that returns a near-future instant once, then throws. */
    static class ThrowingGetNextRunTimeTrigger implements Trigger {
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
            if (calls.getAndIncrement() == 0) {
                return new Date(System.currentTimeMillis() + 100);
            }
            throw new IllegalStateException("trigger failure");
        }

        @Override
        public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
            return false;
        }
    }

    /** A ZonedTrigger that returns the given instants in order, then null. */
    static class TestZonedTrigger implements ZonedTrigger {
        private final ZoneId zone;
        private final List<ZonedDateTime> instants;
        private final AtomicInteger index = new AtomicInteger();

        TestZonedTrigger(ZoneId zone, List<ZonedDateTime> instants) {
            this.zone = zone;
            this.instants = instants;
        }

        @Override
        public ZonedDateTime getNextRunTime(LastExecution lastExecutionInfo, ZonedDateTime taskScheduledTime) {
            int i = index.getAndIncrement();
            return i < instants.size() ? instants.get(i) : null;
        }

        @Override
        public boolean skipRun(LastExecution lastExecutionInfo, ZonedDateTime scheduledRunTime) {
            return false;
        }

        @Override
        public ZoneId getZoneId() {
            return zone;
        }
    }

    private static void awaitQuietly(long millis) {
        try {
            new CountDownLatch(1).await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
