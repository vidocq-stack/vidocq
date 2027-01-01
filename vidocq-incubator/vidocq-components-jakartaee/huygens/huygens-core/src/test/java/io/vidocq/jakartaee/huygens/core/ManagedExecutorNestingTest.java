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
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A task of a bounded managed executor that blocks on the result of its own
 * executor must give its permit back while it waits, so the bound of
 * {@link ExecutorSettings#maxAsync()} never deadlocks; the bound still holds
 * for the tasks that actually run. Completion stages backed by a managed
 * executor also refuse, at the call, any action that implements
 * {@link ManagedTask}.
 * <p>
 * Every test waits on the outer future with a timed, interruptible
 * {@code get}: the {@link Timeout} interrupts the test thread, which fails the
 * test when a deadlock keeps the executor threads blocked.
 */
class ManagedExecutorNestingTest {

    private static ManagedExecutorService boundedExecutor() {
        return Huygens.managedExecutorService("nesting", new ExecutorSettings(true, 1), null);
    }

    // --- a task that blocks on its own executor must not deadlock -------------

    @Test
    @Timeout(10)
    void nestedSupplyAsyncJoin() throws Exception {
        ManagedExecutorService executor = boundedExecutor();
        try {
            CompletableFuture<Integer> outer = executor.supplyAsync(
                    () -> executor.supplyAsync(() -> 42).join());
            assertEquals(42, outer.get(30, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void nestedSubmitGet() throws Exception {
        ManagedExecutorService executor = boundedExecutor();
        try {
            CompletableFuture<Integer> outer = executor.supplyAsync(() -> {
                try {
                    return executor.submit(() -> 42).get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                } catch (ExecutionException e) {
                    throw new IllegalStateException(e);
                }
            });
            assertEquals(42, outer.get(30, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void nestedInvokeAll() throws Exception {
        ManagedExecutorService executor = boundedExecutor();
        try {
            CompletableFuture<List<Future<Integer>>> outer = executor.supplyAsync(() -> {
                try {
                    List<Callable<Integer>> tasks = List.of(() -> 1, () -> 2);
                    return executor.invokeAll(tasks);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            });
            List<Future<Integer>> results = outer.get(30, TimeUnit.SECONDS);
            assertEquals(1, results.get(0).get());
            assertEquals(2, results.get(1).get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void nestedInvokeAny() throws Exception {
        ManagedExecutorService executor = boundedExecutor();
        try {
            CompletableFuture<String> outer = executor.supplyAsync(() -> {
                try {
                    List<Callable<String>> tasks = List.of(() -> "a", () -> "b");
                    return executor.invokeAny(tasks);
                } catch (InterruptedException | ExecutionException e) {
                    throw new IllegalStateException(e);
                }
            });
            String result = outer.get(30, TimeUnit.SECONDS);
            assertTrue(result.equals("a") || result.equals("b"));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void nestedCompletedFutureThenApplyAsyncJoin() throws Exception {
        ManagedExecutorService executor = boundedExecutor();
        try {
            CompletableFuture<Integer> outer = executor.supplyAsync(
                    () -> executor.completedFuture(1).thenApplyAsync(x -> x + 1).join());
            assertEquals(2, outer.get(30, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void boundStillHoldsForIndependentTasks() throws Exception {
        ManagedExecutorService executor = boundedExecutor();
        try {
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch started = new CountDownLatch(1);
            // Counted down when a task starts beyond the bound of one async task.
            CountDownLatch beyondBound = new CountDownLatch(1);
            AtomicInteger running = new AtomicInteger();
            AtomicInteger maxRunning = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(executor.submit(() -> {
                    int now = running.incrementAndGet();
                    if (now > 1) {
                        beyondBound.countDown();
                    }
                    maxRunning.accumulateAndGet(now, Math::max);
                    started.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    } finally {
                        running.decrementAndGet();
                    }
                    return null;
                }));
            }
            // The first task holds the single permit and waits; the others cannot start.
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertFalse(beyondBound.await(200, TimeUnit.MILLISECONDS),
                    "independent tasks must not run beyond maxAsync");
            assertEquals(1, running.get(), "independent tasks must not run beyond maxAsync");
            release.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
            assertEquals(1, maxRunning.get());
        } finally {
            Huygens.shutdown(executor);
        }
    }

    // --- completion stages refuse actions that implement ManagedTask ----------

    @Test
    @Timeout(10)
    void runAsyncRefusesManagedTask() {
        ManagedExecutorService executor = Huygens.managedExecutorService("managed-task",
                ExecutorSettings.defaults(), null);
        try {
            ManagedRunnable task = new ManagedRunnable();
            assertThrows(IllegalArgumentException.class, () -> executor.runAsync(task));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void supplyAsyncRefusesManagedTask() {
        ManagedExecutorService executor = Huygens.managedExecutorService("managed-task",
                ExecutorSettings.defaults(), null);
        try {
            ManagedSupplier task = new ManagedSupplier();
            assertThrows(IllegalArgumentException.class, () -> executor.supplyAsync(task));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void thenRunRefusesManagedTask() {
        ManagedExecutorService executor = Huygens.managedExecutorService("managed-task",
                ExecutorSettings.defaults(), null);
        try {
            CompletableFuture<Object> future = executor.completedFuture("x");
            ManagedRunnable task = new ManagedRunnable();
            assertThrows(IllegalArgumentException.class, () -> future.thenRun(task));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void thenApplyAsyncRefusesManagedTask() {
        ManagedExecutorService executor = Huygens.managedExecutorService("managed-task",
                ExecutorSettings.defaults(), null);
        try {
            CompletableFuture<Object> future = executor.completedFuture("x");
            ManagedFunction task = new ManagedFunction();
            assertThrows(IllegalArgumentException.class, () -> future.thenApplyAsync(task));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void exceptionallyRefusesManagedTask() {
        ManagedExecutorService executor = Huygens.managedExecutorService("managed-task",
                ExecutorSettings.defaults(), null);
        try {
            CompletableFuture<Object> future = executor.completedFuture("x");
            ManagedExceptionFunction task = new ManagedExceptionFunction();
            assertThrows(IllegalArgumentException.class, () -> future.exceptionally(task));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void completeAsyncRefusesManagedTask() {
        ManagedExecutorService executor = Huygens.managedExecutorService("managed-task",
                ExecutorSettings.defaults(), null);
        try {
            CompletableFuture<Object> future = executor.completedFuture("x");
            ManagedSupplier task = new ManagedSupplier();
            assertThrows(IllegalArgumentException.class, () -> future.completeAsync(task));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    @Test
    @Timeout(10)
    void submitStillAcceptsManagedTask() throws Exception {
        ManagedExecutorService executor = Huygens.managedExecutorService("managed-task",
                ExecutorSettings.defaults(), null);
        try {
            Future<Object> future = executor.submit(new ManagedCallable());
            assertEquals("done", future.get(30, TimeUnit.SECONDS));
        } finally {
            Huygens.shutdown(executor);
        }
    }

    /** A {@link Runnable} that is also a {@link ManagedTask}. */
    private static final class ManagedRunnable implements Runnable, ManagedTask {
        @Override
        public void run() {
            // Nothing to run: the refusal happens before the task runs.
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return null;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return Map.of();
        }
    }

    /** A {@link Supplier} that is also a {@link ManagedTask}. */
    private static final class ManagedSupplier implements Supplier<Object>, ManagedTask {
        @Override
        public Object get() {
            return null;
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return null;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return Map.of();
        }
    }

    /** A {@link Function} that is also a {@link ManagedTask}. */
    private static final class ManagedFunction implements Function<Object, Object>, ManagedTask {
        @Override
        public Object apply(Object value) {
            return value;
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return null;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return Map.of();
        }
    }

    /** A {@link Function} of a failure that is also a {@link ManagedTask}. */
    private static final class ManagedExceptionFunction implements Function<Throwable, Object>, ManagedTask {
        @Override
        public Object apply(Throwable failure) {
            return failure;
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return null;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return Map.of();
        }
    }

    /** A {@link Callable} that is also a {@link ManagedTask}. */
    private static final class ManagedCallable implements Callable<Object>, ManagedTask {
        @Override
        public Object call() {
            return "done";
        }

        @Override
        public ManagedTaskListener getManagedTaskListener() {
            return null;
        }

        @Override
        public Map<String, String> getExecutionProperties() {
            return Map.of();
        }
    }
}
