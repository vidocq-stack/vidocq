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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The periodic tasks of the managed scheduled executor service of {@link Huygens}:
 * {@code scheduleAtFixedRate} and {@code scheduleWithFixedDelay}. The runs never
 * overlap, a late fixed-rate run starts at once, a run that throws ends the series
 * and {@code get()} throws an {@link ExecutionException}, and every run sees the
 * context of the scheduling thread. The tests use the "Test" context type of
 * {@link TestThreadContextProvider}.
 */
class ManagedPeriodicTaskTest {

    private static final long TIMEOUT_SECONDS = 10;

    private static Path providerDir;
    private static URLClassLoader providerLoader;

    private ClassLoader initialTccl;

    @BeforeAll
    static void installTestProvider() throws Exception {
        providerDir = Files.createTempDirectory("huygens-test-provider");
        TestProviderFixtures.writeProvider(providerDir);
        providerLoader = TestProviderFixtures.providerLoader(providerDir);
    }

    @AfterAll
    static void removeTestProvider() throws Exception {
        providerLoader.close();
        try (var paths = Files.walk(providerDir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException _) {
                    // Best-effort cleanup of the temporary directory.
                }
            });
        }
    }

    @BeforeEach
    void saveThreadState() {
        initialTccl = Thread.currentThread().getContextClassLoader();
        // The context service loads its providers with the ServiceLoader, which
        // uses the thread context class loader: the emitted test provider is
        // discovered through the loader of its own directory.
        Thread.currentThread().setContextClassLoader(providerLoader);
        TestThreadContextProvider.EVENTS.clear();
    }

    @AfterEach
    void restoreThreadState() {
        Thread.currentThread().setContextClassLoader(initialTccl);
        TestThreadContextProvider.VALUE.remove();
    }

    private static ManagedScheduledExecutorService executor() {
        return Huygens.managedScheduledExecutorService("periodic", ExecutorSettings.defaults(), null);
    }

    @Test
    @Timeout(30)
    void fixedRateRunsAtLeastThreeTimes() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch threeRuns = new CountDownLatch(3);
            ScheduledFuture<?> future = executor.scheduleAtFixedRate(() -> {
                runs.incrementAndGet();
                threeRuns.countDown();
            }, 0, 50, TimeUnit.MILLISECONDS);
            assertTrue(threeRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than three runs");
            future.cancel(false);
            assertTrue(runs.get() >= 3, "less than three runs: " + runs.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void fixedDelayRunsAtLeastThreeTimes() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch threeRuns = new CountDownLatch(3);
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(() -> {
                runs.incrementAndGet();
                threeRuns.countDown();
            }, 0, 50, TimeUnit.MILLISECONDS);
            assertTrue(threeRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than three runs");
            future.cancel(false);
            assertTrue(runs.get() >= 3, "less than three runs: " + runs.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void runsNeverOverlapWhenThePeriodIsShorterThanTheTask() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            AtomicInteger running = new AtomicInteger();
            AtomicInteger maxRunning = new AtomicInteger();
            CountDownLatch twoRuns = new CountDownLatch(2);
            ScheduledFuture<?> future = executor.scheduleAtFixedRate(() -> {
                int current = running.incrementAndGet();
                maxRunning.accumulateAndGet(current, Math::max);
                // Longer than the period: the next run is due while this one runs.
                awaitQuietly(120);
                running.decrementAndGet();
                twoRuns.countDown();
            }, 0, 50, TimeUnit.MILLISECONDS);
            assertTrue(twoRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than two runs");
            future.cancel(false);
            assertEquals(1, maxRunning.get(), "the runs overlapped");
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void aLateFixedRateRunStartsAtOnce() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondRunStarted = new CountDownLatch(1);
        try {
            AtomicInteger runs = new AtomicInteger();
            AtomicLong firstEnded = new AtomicLong();
            AtomicLong secondStarted = new AtomicLong();
            ScheduledFuture<?> future = executor.scheduleAtFixedRate(() -> {
                int run = runs.incrementAndGet();
                if (run == 1) {
                    firstStarted.countDown();
                    awaitQuietly(release);
                    firstEnded.set(System.nanoTime());
                } else if (run == 2) {
                    secondStarted.set(System.nanoTime());
                    secondRunStarted.countDown();
                }
            }, 0, 400, TimeUnit.MILLISECONDS);
            assertTrue(firstStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // Let two periods elapse while the first run is blocked: the due times
            // of the next runs have passed when it ends.
            awaitQuietly(900);
            release.countDown();
            // The second run starts at once, not at the next period boundary.
            assertTrue(secondRunStarted.await(200, TimeUnit.MILLISECONDS), "the late run did not start at once");
            assertTrue(secondStarted.get() - firstEnded.get() < TimeUnit.MILLISECONDS.toNanos(200),
                    "the late fixed-rate run waited for the next period");
            future.cancel(false);
        } finally {
            release.countDown();
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void aFailureEndsTheSeriesAndGetThrows() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch thirdRun = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(() -> {
                int n = runs.incrementAndGet();
                if (n == 2) {
                    throw new IllegalStateException("boom");
                }
                if (n >= 3) {
                    thirdRun.countDown();
                }
            }, 0, 50, TimeUnit.MILLISECONDS);
            ExecutionException thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, thrown.getCause());
            assertEquals("boom", thrown.getCause().getMessage());
            // Wait beyond several periods: the series is over, no third run.
            assertFalse(thirdRun.await(300, TimeUnit.MILLISECONDS), "a run started after the failure");
            assertEquals(2, runs.get(), "a run started after the failure");
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cancelStopsTheSeries() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch twoRuns = new CountDownLatch(2);
            CountDownLatch runAfterCancel = new CountDownLatch(1);
            AtomicBoolean cancelCalled = new AtomicBoolean(false);
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(() -> {
                if (cancelCalled.get()) {
                    runAfterCancel.countDown();
                }
                runs.incrementAndGet();
                twoRuns.countDown();
            }, 0, 50, TimeUnit.MILLISECONDS);
            assertTrue(twoRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than two runs");
            assertTrue(future.cancel(false));
            cancelCalled.set(true);
            assertTrue(future.isCancelled());
            assertThrows(CancellationException.class, () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // Check that no run starts after the cancellation.
            assertFalse(runAfterCancel.await(500, TimeUnit.MILLISECONDS), "a run started after the cancellation");
            assertEquals(2, runs.get(), "a run started after the cancellation");
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void theContextOfTheSchedulingThreadAppliesToEveryRun() throws Exception {
        ContextService context = Huygens.contextService(ContextServiceSettings.defaults());
        ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("periodic-context",
                ExecutorSettings.defaults(), context);
        try {
            TestThreadContextProvider.VALUE.set("scheduling-thread");
            List<String> seen = new CopyOnWriteArrayList<>();
            CountDownLatch threeRuns = new CountDownLatch(3);
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(() -> {
                seen.add(TestThreadContextProvider.VALUE.get());
                threeRuns.countDown();
            }, 0, 50, TimeUnit.MILLISECONDS);
            // Changing the context now must not affect the runs: it was captured
            // when the task was scheduled.
            TestThreadContextProvider.VALUE.set("changed-after-scheduling");
            assertTrue(threeRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "less than three runs");
            future.cancel(false);
            assertTrue(seen.size() >= 3, "less than three runs seen: " + seen);
            for (String value : seen) {
                assertEquals("scheduling-thread", value, "a run saw the wrong context");
            }
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void theEventsOfTwoRuns() throws Exception {
        ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("periodic-events",
                ExecutorSettings.defaults(), Huygens.contextService(ContextServiceSettings.defaults()));
        try {
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener();
            AtomicInteger runs = new AtomicInteger();
            // The second run throws: the series ends, no submission of a third run.
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                        if (runs.incrementAndGet() == 2) {
                            throw new IllegalStateException("boom");
                        }
                    }, listener), 0, 50, TimeUnit.MILLISECONDS);
            assertThrows(ExecutionException.class, () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // Each run: starting, done; then the submission of the next one.
            assertEquals(List.of("submitted", "starting", "done:null", "submitted", "starting",
                    "done:IllegalStateException"), listener.events);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void aNonPositivePeriodOrDelayIsRefused() {
        ManagedScheduledExecutorService executor = executor();
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> executor.scheduleAtFixedRate(() -> {
                    }, 0, 0, TimeUnit.MILLISECONDS));
            assertThrows(IllegalArgumentException.class,
                    () -> executor.scheduleAtFixedRate(() -> {
                    }, 0, -5, TimeUnit.MILLISECONDS));
            assertThrows(IllegalArgumentException.class,
                    () -> executor.scheduleWithFixedDelay(() -> {
                    }, 0, 0, TimeUnit.MILLISECONDS));
            assertThrows(IllegalArgumentException.class,
                    () -> executor.scheduleWithFixedDelay(() -> {
                    }, 0, -5, TimeUnit.MILLISECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void thePeriodicRunsTakeNoPermitOfMaxAsync() throws Exception {
        ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("periodic-bounded",
                new ExecutorSettings(true, 1), null);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch started = new CountDownLatch(1);
            // The single task holds the only permit of maxAsync = 1 and blocks.
            executor.submit(() -> {
                started.countDown();
                awaitQuietly(release);
                return null;
            });
            assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // The periodic runs take no permit: they run although the bound is taken.
            CountDownLatch twoRuns = new CountDownLatch(2);
            executor.scheduleAtFixedRate(twoRuns::countDown, 0, 50, TimeUnit.MILLISECONDS);
            assertTrue(twoRuns.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "the periodic runs took a permit of the maxAsync bound");
        } finally {
            release.countDown();
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void getInTaskDoneOfAFailingRunReturnsTheFailure() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            AtomicInteger runs = new AtomicInteger();
            AtomicReference<Throwable> getError = new AtomicReference<>();
            CountDownLatch doneCalled = new CountDownLatch(1);
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener() {
                        @Override
                        public void taskDone(Future<?> future, jakarta.enterprise.concurrent.ManagedExecutorService executor,
                                Object task, Throwable exception) {
                            super.taskDone(future, executor, task, exception);
                            if (exception != null) {
                                try {
                                    ((ScheduledFuture<?>) future).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                                } catch (Throwable t) {
                                    getError.set(t);
                                } finally {
                                    doneCalled.countDown();
                                }
                            }
                        }
                    };
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                        if (runs.incrementAndGet() == 1) {
                            throw new IllegalStateException("boom");
                        }
                    }, listener), 0, 50, TimeUnit.MILLISECONDS);
            assertTrue(doneCalled.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "taskDone was not called");
            assertInstanceOf(ExecutionException.class, getError.get(),
                    "get() in taskDone should throw ExecutionException, got: " + getError.get());
            assertInstanceOf(IllegalStateException.class, ((ExecutionException) getError.get()).getCause());
            assertEquals("boom", ((ExecutionException) getError.get()).getCause().getMessage());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cancelFromTaskStartingStopsTheRun() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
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
            CountDownLatch commandRan = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                        runs.incrementAndGet();
                        commandRan.countDown();
                    }, listener),
                    0, 50, TimeUnit.MILLISECONDS);
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertTrue(future.isCancelled());
            // Let the run thread get past the cancellation: the command must not have run.
            assertFalse(commandRan.await(200, TimeUnit.MILLISECONDS),
                    "the command ran although cancelled during taskStarting");
            assertEquals(0, runs.get(), "the command ran although cancelled during taskStarting");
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
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(
                    new ManagedScheduledListenerTest.TestRunnable(runs::incrementAndGet, listener),
                    0, 50, TimeUnit.MILLISECONDS);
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
    void aNegativeInitialDelayOfAFixedRateStartsAtOnceWithoutCatchUpBurst() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch firstRun = new CountDownLatch(1);
            CountDownLatch secondRun = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.scheduleAtFixedRate(() -> {
                if (runs.incrementAndGet() == 1) {
                    firstRun.countDown();
                } else {
                    secondRun.countDown();
                }
            }, -10, 1, TimeUnit.SECONDS);
            assertTrue(firstRun.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the first run did not start at once");
            // A negative initial delay is treated as zero: one run at once, then one per
            // period — no burst of catch-up runs.
            assertFalse(secondRun.await(300, TimeUnit.MILLISECONDS), "a burst of catch-up runs: " + runs.get());
            assertEquals(1, runs.get(), "a burst of catch-up runs: " + runs.get());
            future.cancel(false);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void aNegativeInitialDelayOfAFixedDelayStartsAtOnce() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch firstRun = new CountDownLatch(1);
            CountDownLatch secondRun = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(() -> {
                if (runs.incrementAndGet() == 1) {
                    firstRun.countDown();
                } else {
                    secondRun.countDown();
                }
            }, -10, 1, TimeUnit.SECONDS);
            assertTrue(firstRun.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the first run did not start at once");
            assertFalse(secondRun.await(300, TimeUnit.MILLISECONDS), "a burst of catch-up runs: " + runs.get());
            assertEquals(1, runs.get(), "a burst of catch-up runs: " + runs.get());
            future.cancel(false);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void cancelFromTaskSubmittedDoesNotArmThePeriodicTask() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        try {
            AtomicInteger runs = new AtomicInteger();
            ManagedScheduledListenerTest.RecordingListener listener =
                    new ManagedScheduledListenerTest.RecordingListener() {
                        @Override
                        public void taskSubmitted(Future<?> future, jakarta.enterprise.concurrent.ManagedExecutorService executor,
                                Object task) {
                            super.taskSubmitted(future, executor, task);
                            future.cancel(false);
                        }
                    };
            CountDownLatch runStarted = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.scheduleWithFixedDelay(
                    new ManagedScheduledListenerTest.TestRunnable(() -> {
                        runs.incrementAndGet();
                        runStarted.countDown();
                    }, listener),
                    10, 1, TimeUnit.SECONDS);
            assertTrue(future.isCancelled());
            assertTrue(listener.awaitDone(), "taskDone was not called");
            assertEquals(List.of("submitted", "aborted:CancellationException", "done:CancellationException"),
                    listener.events);
            // The future was never armed: no remaining delay.
            assertEquals(0, future.getDelay(TimeUnit.NANOSECONDS));
            assertFalse(runStarted.await(200, TimeUnit.MILLISECONDS),
                    "a run started although cancelled during taskSubmitted");
            assertEquals(0, runs.get(), "a run started although cancelled during taskSubmitted");
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(30)
    void aLateFixedRateRunReArmsWithAFreshTimerFuture() throws Exception {
        ManagedScheduledExecutorService executor = executor();
        CountDownLatch release = new CountDownLatch(1);
        try {
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch firstStarted = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.scheduleAtFixedRate(() -> {
                if (runs.incrementAndGet() == 1) {
                    firstStarted.countDown();
                    awaitQuietly(release);
                }
            }, 0, 300, TimeUnit.MILLISECONDS);
            assertTrue(firstStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // Let the first run fall late: the following runs start at once (a delay near
            // zero), the path where the timer can fire before the arming thread stores
            // its future.
            awaitQuietly(700);
            release.countDown();
            // Once the catch-up is over, the timer future tracks the pending arming: its
            // delay is positive while the next run is awaited.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            long delay = 0;
            while (System.nanoTime() < deadline) {
                delay = future.getDelay(TimeUnit.MILLISECONDS);
                if (delay > 0) {
                    break;
                }
                awaitQuietly(5);
            }
            assertTrue(delay > 0, "the timer future does not track the pending arming: delay=" + delay);
            future.cancel(false);
        } finally {
            release.countDown();
            Huygens.shutdown(executor);
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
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
