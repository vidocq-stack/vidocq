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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The managed scheduled executor service of {@link Huygens}: the one-shot tasks
 * scheduled with a delay, run on the executor's threads with the context of the
 * scheduling thread, without taking a permit of the maxAsync bound. The tests use
 * the "Test" context type of {@link TestThreadContextProvider}.
 */
class ManagedScheduledExecutorTest {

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

    @Test
    void callableReturnsItsResultAfterTheDelayAndNotBefore() throws Exception {
        ManagedScheduledExecutorService executor =
                Huygens.managedScheduledExecutorService("scheduled", ExecutorSettings.defaults(), null);
        try {
            long start = System.nanoTime();
            ScheduledFuture<String> future = executor.schedule(() -> "done", 300, TimeUnit.MILLISECONDS);
            assertThrows(TimeoutException.class, () -> future.get(100, TimeUnit.MILLISECONDS),
                    "the task ran before the delay");
            assertEquals("done", future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(300),
                    "the task ran before the delay");
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void runnableRunsAndItsFutureReturnsNull() throws Exception {
        ManagedScheduledExecutorService executor =
                Huygens.managedScheduledExecutorService("scheduled-runnable", ExecutorSettings.defaults(), null);
        try {
            AtomicBoolean ran = new AtomicBoolean();
            ScheduledFuture<?> future = executor.schedule(() -> ran.set(true), 50, TimeUnit.MILLISECONDS);
            assertNull(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(ran.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void getDelayDecreases() throws Exception {
        ManagedScheduledExecutorService executor =
                Huygens.managedScheduledExecutorService("scheduled-delay", ExecutorSettings.defaults(), null);
        try {
            ScheduledFuture<?> future = executor.schedule(() -> {
            }, 5, TimeUnit.SECONDS);
            long first = future.getDelay(TimeUnit.MILLISECONDS);
            // Lets time pass: nothing counts this latch down.
            new CountDownLatch(1).await(200, TimeUnit.MILLISECONDS);
            long second = future.getDelay(TimeUnit.MILLISECONDS);
            assertTrue(second < first, "getDelay did not decrease: " + first + " then " + second);
            future.cancel(false);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void zeroAndNegativeDelayRunAtOnce() throws Exception {
        ManagedScheduledExecutorService executor =
                Huygens.managedScheduledExecutorService("scheduled-at-once", ExecutorSettings.defaults(), null);
        try {
            ScheduledFuture<String> zero = executor.schedule(() -> "zero", 0, TimeUnit.MILLISECONDS);
            ScheduledFuture<String> negative = executor.schedule(() -> "negative", -5, TimeUnit.MILLISECONDS);
            assertEquals("zero", zero.get(2, TimeUnit.SECONDS));
            assertEquals("negative", negative.get(2, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void taskSeesTheContextOfTheSchedulingThreadNotOfTheTimer() throws Exception {
        ContextService context = Huygens.contextService(ContextServiceSettings.defaults());
        ManagedScheduledExecutorService executor =
                Huygens.managedScheduledExecutorService("ctx-scheduled", ExecutorSettings.defaults(), context);
        try {
            TestThreadContextProvider.VALUE.set("scheduling-thread");
            AtomicReference<String> seenContext = new AtomicReference<>();
            AtomicReference<String> seenThread = new AtomicReference<>();
            ScheduledFuture<?> future = executor.schedule(() -> {
                seenContext.set(TestThreadContextProvider.VALUE.get());
                seenThread.set(Thread.currentThread().getName());
            }, 100, TimeUnit.MILLISECONDS);
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("scheduling-thread", seenContext.get(),
                    "the task did not see the context of the scheduling thread");
            assertTrue(seenThread.get().startsWith("ctx-scheduled-"),
                    "the task did not run on an executor thread: " + seenThread.get());
            assertFalse(seenThread.get().endsWith("-timer"),
                    "the task ran on the timer thread: " + seenThread.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void aThrowingTaskGivesAnExecutionException() {
        ManagedScheduledExecutorService executor =
                Huygens.managedScheduledExecutorService("scheduled-throws", ExecutorSettings.defaults(), null);
        try {
            ScheduledFuture<String> future = executor.schedule(() -> {
                throw new IllegalStateException("boom");
            }, 50, TimeUnit.MILLISECONDS);
            ExecutionException thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, thrown.getCause());
            assertEquals("boom", thrown.getCause().getMessage());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void cancelBeforeTheDelayPreventsTheRun() throws Exception {
        ManagedScheduledExecutorService executor =
                Huygens.managedScheduledExecutorService("scheduled-cancel", ExecutorSettings.defaults(), null);
        try {
            AtomicBoolean ran = new AtomicBoolean();
            CountDownLatch ranLatch = new CountDownLatch(1);
            ScheduledFuture<?> future = executor.schedule(() -> {
                ran.set(true);
                ranLatch.countDown();
            }, 300, TimeUnit.MILLISECONDS);
            assertTrue(future.cancel(false));
            assertTrue(future.isCancelled());
            assertThrows(CancellationException.class, () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // Wait beyond the delay: the task must never run.
            assertFalse(ranLatch.await(1, TimeUnit.SECONDS), "the task ran although cancelled");
            assertFalse(ran.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void shutdownCancelsThePendingFuturesAndRejectsLaterSchedules() {
        ManagedScheduledExecutorService executor =
                Huygens.managedScheduledExecutorService("scheduled-shutdown", ExecutorSettings.defaults(), null);
        AtomicBoolean ran = new AtomicBoolean();
        ScheduledFuture<?> pending = executor.schedule(() -> ran.set(true), 10, TimeUnit.SECONDS);
        Huygens.shutdown(executor);
        assertTrue(pending.isCancelled());
        assertThrows(CancellationException.class, () -> pending.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertThrows(RejectedExecutionException.class,
                () -> executor.schedule(() -> {
                }, 0, TimeUnit.MILLISECONDS));
        assertThrows(RejectedExecutionException.class,
                () -> executor.schedule(() -> "late", 0, TimeUnit.MILLISECONDS));
        assertFalse(ran.get(), "the pending task ran although the executor was shut down");
    }

    @Test
    void aScheduledTaskRunsAlthoughMaxAsyncIsTakenByABlockedTask() throws Exception {
        ManagedScheduledExecutorService executor = Huygens.managedScheduledExecutorService("bounded-scheduled",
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
            // The scheduled task takes no permit: it runs although the bound is taken.
            ScheduledFuture<String> scheduled = executor.schedule(() -> "ran", 50, TimeUnit.MILLISECONDS);
            assertEquals("ran", scheduled.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            Huygens.shutdown(executor);
        }
    }

    @Test
    void theInheritedSubmitExecuteAndRunAsyncKeepTheirBehaviour() throws Exception {
        ManagedScheduledExecutorService executor =
                Huygens.managedScheduledExecutorService("scheduled-inherited", ExecutorSettings.defaults(), null);
        try {
            assertEquals("submit", executor.submit(() -> "submit").get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CompletableFuture<Void> async = executor.runAsync(() -> {
            });
            async.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            CountDownLatch latch = new CountDownLatch(1);
            executor.execute(latch::countDown);
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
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
}
