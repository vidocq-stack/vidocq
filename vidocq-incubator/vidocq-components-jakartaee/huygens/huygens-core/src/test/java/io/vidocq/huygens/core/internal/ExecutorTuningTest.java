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

import io.vidocq.huygens.core.Huygens;
import io.vidocq.huygens.core.MaxAsyncExempt;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The tuning attributes of a definition ({@link Huygens.Tuning}): {@code maxAsync} bounds
 * the concurrently running tasks, {@code hungTaskThresholdMillis} reports a task still
 * running after the delay — the attributes the Concurrency TCK definitions use.
 */
class ExecutorTuningTest {

    private static final long TIMEOUT_SECONDS = 10;

    @Test
    void maxAsyncBoundsTheConcurrentlyRunningTasks() throws Exception {
        var tuning = new ExecutorTuning(new Huygens.Tuning(2, -1));
        var running = new AtomicInteger();
        var maxSeen = new AtomicInteger();
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(2);
        Runnable task = tuning.tuned(() -> {
            int now = running.incrementAndGet();
            maxSeen.accumulateAndGet(now, Math::max);
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            running.decrementAndGet();
        }, "task");
        var threads = List.of(new Thread(task), new Thread(task), new Thread(task));
        threads.forEach(Thread::start);

        assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "two tasks start");
        assertEquals(2, running.get(), "the third waits for a permit");
        release.countDown();
        for (Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        }
        assertEquals(2, maxSeen.get(), "never more than maxAsync tasks run concurrently");
        tuning.close();
    }

    @Test
    void hungTaskThresholdReportsATaskStillRunning() throws Exception {
        var reported = new CountDownLatch(1);
        var tuning = new ExecutorTuning(new Huygens.Tuning(-1, 100), identity -> reported.countDown());
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var thread = new Thread(tuning.tuned(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }, "slow-task"));
        thread.start();

        assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(reported.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "the watchdog reports the task still running after the threshold");
        release.countDown();
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        tuning.close();
    }

    @Test
    void aTaskFinishedBeforeTheThresholdIsNotReported() throws Exception {
        var reported = new CountDownLatch(1);
        var tuning = new ExecutorTuning(new Huygens.Tuning(-1, 200), identity -> reported.countDown());

        tuning.tuned(() -> { }, "fast-task").run();

        assertFalse(reported.await(400, TimeUnit.MILLISECONDS), "no report once the task completed");
        tuning.close();
    }

    @Test
    void theExecutorAppliesItsTuning() throws Exception {
        try (var executor = new HuygensManagedExecutorService(ContextCapture.of(List.of()), Map.of(),
                new Huygens.Tuning(1, -1))) {
            var running = new AtomicInteger();
            var maxSeen = new AtomicInteger();
            var release = new CountDownLatch(1);
            var started = new CountDownLatch(1);
            Runnable task = () -> {
                int now = running.incrementAndGet();
                maxSeen.accumulateAndGet(now, Math::max);
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                running.decrementAndGet();
            };
            Future<?> first;
            Future<?> second;
            try {
                first = executor.submit(task);
                second = executor.submit(task);

                assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "one task runs");
                assertEquals(1, running.get(), "the second waits for the maxAsync permit");
            } finally {
                release.countDown();
            }
            first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            second.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(1, maxSeen.get(), "never more than one task runs concurrently");
        }
    }

    @Test
    void runAsyncAndDependentStagesAlsoWaitForAMaxAsyncPermit() throws Exception {
        try (var executor = new HuygensManagedExecutorService(ContextCapture.of(List.of()), Map.of(),
                new Huygens.Tuning(2, -1))) {
            var running = new AtomicInteger();
            var maxSeen = new AtomicInteger();
            var release = new CountDownLatch(1);
            var started = new CountDownLatch(2);
            Runnable task = () -> {
                int now = running.incrementAndGet();
                maxSeen.accumulateAndGet(now, Math::max);
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                running.decrementAndGet();
            };

            // The Concurrency TCK scenario: runAsync, submit and execute on a maxAsync=2 executor.
            CompletableFuture<Void> first;
            Future<?> second;
            try {
                first = executor.runAsync(task);
                second = executor.submit(task);
                executor.execute(task);

                assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "two tasks start");
                assertEquals(2, running.get(), "the third task waits for a permit, whatever the submission path");
            } finally {
                release.countDown();
            }
            first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            second.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(2, maxSeen.get(), "never more than maxAsync tasks run concurrently");
        }
    }

    @Test
    void aRunAtScheduledTaskIgnoresTheMaxAsyncBound() throws Exception {
        var tuning = new ExecutorTuning(new Huygens.Tuning(1, -1));
        var release = new CountDownLatch(1);
        var holderStarted = new CountDownLatch(1);
        Thread holder = new Thread(tuning.tuned(() -> {
            holderStarted.countDown();
            try {
                release.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }, "holder"));
        holder.start();
        assertTrue(holderStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the holder takes the only permit");
        try {
            // Spec javadoc of maxAsync: the bound "does not apply to tasks that are scheduled
            // via Asynchronous#runAt()" — the runAt task runs with no permit left.
            var ran = new CountDownLatch(1);
            MaxAsyncExempt runAtTask = ran::countDown;
            Thread runAt = new Thread(tuning.tuned(runAtTask, "runAt"));
            runAt.start();
            assertTrue(ran.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the runAt task ignores maxAsync");
            runAt.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        } finally {
            release.countDown();
            holder.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            tuning.close();
        }
    }

    @Test
    @SuppressWarnings("java:S2093") // try-with-resources is impossible here: close() throws
    // IllegalStateException by design (audit violation D) — the container path is the cleanup
    void aRunAtTaskScheduledOnATunedExecutorRunsWhileThePermitIsHeld() throws Exception {
        var executor = new HuygensManagedScheduledExecutorService(ContextCapture.of(List.of()), Map.of(),
                new Huygens.Tuning(1, -1));
        try {
            var release = new CountDownLatch(1);
            var holderStarted = new CountDownLatch(1);
            executor.execute(() -> {
                holderStarted.countDown();
                try {
                    release.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(holderStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the holder takes the only permit");
            try {
                var ran = new CountDownLatch(1);
                MaxAsyncExempt runAtTask = ran::countDown;
                executor.schedule(runAtTask, 0, TimeUnit.MILLISECONDS);
                assertTrue(ran.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        "the runAt task runs while the only maxAsync permit is held");
            } finally {
                release.countDown();
            }
        } finally {
            executor.shutdownNowContainer();
        }
    }

    @Test
    void theTuningRecordRejectsInvalidValues() {
        assertThrows(IllegalArgumentException.class, () -> new Huygens.Tuning(0, -1));
        assertThrows(IllegalArgumentException.class, () -> new Huygens.Tuning(-2, -1));
        assertThrows(IllegalArgumentException.class, () -> new Huygens.Tuning(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> new Huygens.Tuning(-1, -2));
    }
}
