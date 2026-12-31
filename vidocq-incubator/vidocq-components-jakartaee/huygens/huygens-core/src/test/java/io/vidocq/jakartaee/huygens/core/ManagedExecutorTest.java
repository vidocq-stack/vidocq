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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.enterprise.concurrent.ManagedExecutorService;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The managed executor service of {@link Huygens}: the threads it runs the tasks
 * on, the bound of asynchronous tasks, the lifecycle and the shutdown by
 * {@link Huygens#shutdown(ManagedExecutorService)}.
 */
class ManagedExecutorTest {

    private static final long TIMEOUT_SECONDS = 10;

    @Test
    void submitRunsOnAVirtualThread() throws Exception {
        ManagedExecutorService executor = Huygens.managedExecutorService("virtual", ExecutorSettings.defaults(), null);
        try {
            boolean virtual = executor.submit(() -> Thread.currentThread().isVirtual()).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(virtual);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void platformSettingsRunOnAPlatformThread() throws Exception {
        ManagedExecutorService executor = Huygens.managedExecutorService("platform", new ExecutorSettings(false, 0), null);
        try {
            boolean virtual = executor.submit(() -> Thread.currentThread().isVirtual()).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertFalse(virtual);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void maxAsyncBoundsRunningTasks() throws Exception {
        ManagedExecutorService executor = Huygens.managedExecutorService("bounded", new ExecutorSettings(true, 2), null);
        try {
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch started = new CountDownLatch(2);
            AtomicInteger running = new AtomicInteger();
            AtomicInteger maxRunning = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                futures.add(executor.submit(() -> {
                    int now = running.incrementAndGet();
                    maxRunning.accumulateAndGet(now, Math::max);
                    started.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        running.decrementAndGet();
                    }
                    return null;
                }));
            }
            // The first two tasks hold the bound and wait; the four others cannot start.
            assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Thread.sleep(200);
            assertEquals(2, running.get());
            release.countDown();
            for (Future<?> future : futures) {
                future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
            assertEquals(2, maxRunning.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void lifecycleMethodsThrow() {
        ManagedExecutorService executor = Huygens.managedExecutorService("lifecycle", ExecutorSettings.defaults(), null);
        try {
            assertThrows(IllegalStateException.class, executor::shutdown);
            assertThrows(IllegalStateException.class, executor::shutdownNow);
            assertThrows(IllegalStateException.class, executor::isShutdown);
            assertThrows(IllegalStateException.class, executor::isTerminated);
            assertThrows(IllegalStateException.class, () -> executor.awaitTermination(1, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, executor::close);
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void invokeAllAndInvokeAnyReturn() throws Exception {
        ManagedExecutorService executor = Huygens.managedExecutorService("invoke", ExecutorSettings.defaults(), null);
        try {
            List<Callable<String>> tasks = List.of(() -> "a", () -> "b", () -> "c");
            List<Future<String>> results = executor.invokeAll(tasks);
            assertEquals(3, results.size());
            for (int i = 0; i < results.size(); i++) {
                assertEquals(List.of("a", "b", "c").get(i), results.get(i).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
            String any = executor.invokeAny(List.of(() -> "x", () -> "y"));
            assertTrue(any.equals("x") || any.equals("y"));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    void shutdownByHuygensRejectsAndCancelsQueued() throws Exception {
        ManagedExecutorService executor = Huygens.managedExecutorService("shutdown", new ExecutorSettings(true, 2), null);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(2);
        AtomicInteger ran = new AtomicInteger();
        // The two first tasks hold the bound of two asynchronous tasks.
        executor.submit(() -> {
            started.countDown();
            awaitQuietly(release);
            return null;
        });
        executor.submit(() -> {
            started.countDown();
            awaitQuietly(release);
            return null;
        });
        assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        // This one is queued: no permit is free until the two first tasks release it.
        Future<?> queued = executor.submit(() -> {
            ran.incrementAndGet();
            return null;
        });
        Huygens.shutdown(executor);
        assertThrows(RejectedExecutionException.class, () -> executor.submit(() -> null));
        assertTrue(queued.isDone());
        assertEquals(0, ran.get());
        release.countDown();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
