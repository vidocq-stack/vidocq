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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

/**
 * H1 (PLAN.md): the {@code ManagedExecutorService} contract on virtual threads —
 * submit/execute/invokeAll/invokeAny, lifecycle, rejection, and the completion-stage
 * factory methods. Context propagation (the spec SPI and {@code ContextService}) is H2.
 */
class HuygensManagedExecutorServiceTest {

    private static final long TIMEOUT_SECONDS = 5;

    @Test
    void submitRunsTheTaskOnAVirtualThread() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            boolean virtual = executor.submit(() -> Thread.currentThread().isVirtual())
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(virtual, "tasks must run on virtual threads (PLAN.md D4)");
        }
    }

    @Test
    void executeRunsTheRunnableOnAVirtualThread() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var latch = new CountDownLatch(1);
            var virtual = new AtomicBoolean();
            executor.execute(() -> {
                virtual.set(Thread.currentThread().isVirtual());
                latch.countDown();
            });
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(virtual.get());
        }
    }

    @Test
    void twoSubmittedTasksRunOnDistinctVirtualThreads() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var first = new AtomicReference<Thread>();
            var second = new AtomicReference<Thread>();
            var latch = new CountDownLatch(2);
            executor.execute(() -> {
                first.set(Thread.currentThread());
                latch.countDown();
            });
            executor.execute(() -> {
                second.set(Thread.currentThread());
                latch.countDown();
            });
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertNotSame(first.get(), second.get(), "each task gets its own virtual thread");
        }
    }

    @Test
    void invokeAllReturnsEveryResult() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var futures = executor.invokeAll(List.of(
                    () -> 1,
                    () -> 2,
                    () -> 3));
            assertEquals(3, futures.size());
            assertEquals(List.of(1, 2, 3), futures.stream().map(f -> {
                try {
                    return f.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }).toList());
        }
    }

    @Test
    void invokeAnyReturnsTheFirstCompletedResult() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            String result = executor.invokeAny(List.of(
                    () -> {
                        // simulate a slow task
                        LockSupport.parkNanos(Duration.ofSeconds(2).toNanos());
                        return "slow";
                    },
                    () -> "fast"),
                    TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("fast", result);
        }
    }

    @Test
    void containerShutdownRejectsNewTasks() {
        var executor = new HuygensManagedExecutorService();
        executor.shutdownContainer();
        assertTrue(executor.isShutdownContainer());
        assertThrows(RejectedExecutionException.class, () -> executor.execute(() -> {
        }));
        assertThrows(RejectedExecutionException.class, () -> executor.submit(() -> 1));
    }

    @Test
    void awaitTerminationCompletesAfterContainerShutdown() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            executor.submit(() -> {
                LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
                return "done";
            }).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            executor.shutdownContainer();
            assertTrue(executor.awaitTerminationContainer(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(executor.isTerminatedContainer());
        }
    }

    @Test
    void completedFutureIsDoneAndItsDependentStagesRunOnThisExecutor() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var future = executor.completedFuture(41);
            assertTrue(future.isDone());
            assertEquals(41, future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // thenApplyAsync without an explicit executor uses the future's default
            // executor, which must be this ManagedExecutorService (spec javadoc).
            assertEquals(42, future.thenApplyAsync(x -> x + 1).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(future.thenApplyAsync(x -> Thread.currentThread().isVirtual())
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void completedStageIsDone() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var stage = executor.completedStage("ok");
            assertEquals("ok", stage.toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void failedFutureCompletesExceptionally() {
        try (var executor = new HuygensManagedExecutorService()) {
            var future = executor.failedFuture(new IllegalStateException("boom"));
            assertTrue(future.isCompletedExceptionally());
            var thrown = assertThrows(ExecutionException.class,
                    () -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(thrown.getCause() instanceof IllegalStateException);
        }
    }

    @Test
    void failedStageCompletesExceptionally() {
        try (var executor = new HuygensManagedExecutorService()) {
            var stage = executor.failedStage(new IllegalArgumentException("bad"));
            assertTrue(stage.toCompletableFuture().isCompletedExceptionally());
        }
    }

    @Test
    void newIncompleteFutureIsNotDone() {
        try (var executor = new HuygensManagedExecutorService()) {
            assertFalse(executor.newIncompleteFuture().isDone());
        }
    }

    @Test
    void supplyAsyncRunsOnAVirtualThread() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            boolean virtual = executor.supplyAsync(() -> Thread.currentThread().isVirtual())
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(virtual);
        }
    }

    @Test
    void runAsyncRunsOnAVirtualThread() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var virtual = new AtomicBoolean();
            executor.runAsync(() -> virtual.set(Thread.currentThread().isVirtual()))
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(virtual.get());
        }
    }

    @Test
    void copyCompletesWhenTheSourceStageCompletes() throws Exception {
        try (var executor = new HuygensManagedExecutorService()) {
            var source = new CompletableFuture<String>();
            var copy = executor.copy(source);
            assertFalse(copy.isDone());
            source.complete("value");
            assertEquals("value", copy.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void copyPropagatesTheSourceFailure() {
        try (var executor = new HuygensManagedExecutorService()) {
            var source = new CompletableFuture<String>();
            var copy = executor.copy(source);
            source.completeExceptionally(new IllegalStateException("boom"));
            assertTrue(copy.isCompletedExceptionally());
            var thrown = assertThrows(ExecutionException.class,
                    () -> copy.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertTrue(thrown.getCause() instanceof IllegalStateException);
        }
    }

    @Test
    void lifecycleMethodsThrowIllegalStateExceptionToApplications() {
        try (var executor = new HuygensManagedExecutorService()) {
            assertThrows(IllegalStateException.class, executor::shutdown,
                    "the application server manages the lifecycle (Concurrency 3.1, MES provider requirements)");
            assertThrows(IllegalStateException.class, executor::shutdownNow);
            assertThrows(IllegalStateException.class, executor::isShutdown);
            assertThrows(IllegalStateException.class, executor::isTerminated);
            assertThrows(IllegalStateException.class, () -> executor.awaitTermination(1, TimeUnit.SECONDS));
        }
    }
}
