package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;

import io.vidocq.huygens.core.contract.ContractSupport.Event;
import io.vidocq.huygens.core.contract.ContractSupport.Invocation;
import io.vidocq.huygens.core.contract.ContractSupport.ManagedCallable;
import io.vidocq.huygens.core.contract.ContractSupport.RecordingListener;

/**
 * Contract tests for the JDK-inherited submission methods: {@code execute}, {@code submit} x3,
 * {@code invokeAll} x2, {@code invokeAny} x2 (rows C5, D1–D8 of AUDIT.md).
 * Citations: JDK 25 Javadoc, java.util.concurrent.Executor / ExecutorService.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SubmitExecuteTest {

    private ManagedScheduledExecutorService executor;

    @BeforeEach
    void setUp() {
        executor = ContractSupport.newExecutor();
    }

    @AfterEach
    void tearDown() {
        if (executor != null) {
            ContractSupport.shutdown(executor);
        }
    }

    @Test
    void executeRunsTheCommand() throws Exception {
        // Row D1 — JDK 25 Executor.execute: "Executes the given command at some time in the future."
        // Row C5 — JDK 25 ScheduledExecutorService: "Commands submitted using the
        // Executor.execute(Runnable) and ExecutorService submit methods are scheduled with a
        // requested delay of zero."
        CountDownLatch ran = new CountDownLatch(1);
        executor.execute(ran::countDown);
        ContractSupport.await(ran, "executed command to run");
    }

    @Test
    void executeNullCommandThrowsNPE() {
        // Row D1 — "NullPointerException - if command is null".
        assertThrows(NullPointerException.class, () -> executor.execute(null), "row D1: null command");
    }

    @Test
    void submitRunnableReturnsNullUponCompletion() throws Exception {
        // Row D2 — JDK 25 ExecutorService.submit(Runnable): "The Future's get method will return
        // null upon successful completion."
        CountDownLatch ran = new CountDownLatch(1);
        Future<?> future = executor.submit(ran::countDown);
        ContractSupport.await(ran, "submitted runnable to run");
        assertNull(future.get(30, TimeUnit.SECONDS), "row D2: get() must return null");
    }

    @Test
    void submitRunnableWithResultReturnsTheGivenResult() throws Exception {
        // Row D3 — JDK 25 submit(Runnable, T): "The Future's get method will return the given result
        // upon successful completion."
        CountDownLatch ran = new CountDownLatch(1);
        Future<String> future = executor.submit(ran::countDown, "given");
        ContractSupport.await(ran, "submitted runnable to run");
        assertEquals("given", future.get(30, TimeUnit.SECONDS), "row D3: get() must return the given result");
    }

    @Test
    void submitCallableReturnsTheTaskResult() throws Exception {
        // Row D4 — JDK 25 submit(Callable): "The Future's get method will return the task's result
        // upon successful completion."
        Future<String> future = executor.submit(() -> "task-result");
        assertEquals("task-result", future.get(30, TimeUnit.SECONDS), "row D4: get() must return the result");
    }

    @Test
    void submitNullTaskThrowsNPE() {
        // Rows D2/D3/D4 — "NullPointerException - if the task is null".
        assertThrows(NullPointerException.class, () -> executor.submit((Runnable) null), "row D2");
        assertThrows(NullPointerException.class, () -> executor.submit((Runnable) null, "r"), "row D3");
        assertThrows(NullPointerException.class, () -> executor.submit((Callable<Object>) null), "row D4");
    }

    @Test
    void invokeAllReturnsFuturesInIterationOrderAllDone() throws Exception {
        // Row D5 — JDK 25 invokeAll(Collection): "Executes the given tasks, returning a list of
        // Futures holding their status and results when all complete. Future.isDone() is true for
        // each element of the returned list." Return: "in the same sequential order as produced by
        // the iterator for the given task list".
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int value = i;
            tasks.add(() -> {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(60 - value * 20)); // mix completion order
                return value;
            });
        }
        List<Future<Integer>> futures = executor.invokeAll(tasks);
        assertEquals(3, futures.size(), "row D5: one Future per task");
        for (int i = 0; i < 3; i++) {
            assertTrue(futures.get(i).isDone(), "row D5: isDone() must be true for each element");
            assertEquals(i, futures.get(i).get(30, TimeUnit.SECONDS),
                    "row D5: results must be in iterator order");
        }
    }

    @Test
    void invokeAllRejectsNullCollectionAndNullElement() {
        // Row D5 — "NullPointerException - if tasks or any of its elements are null".
        assertThrows(NullPointerException.class, () -> executor.invokeAll(null), "row D5: null collection");
        assertThrows(NullPointerException.class,
                () -> executor.invokeAll(Arrays.asList(() -> "a", null)), "row D5: null element");
    }

    @Test
    void invokeAllWithTimeoutCancelsUnfinishedTasks() throws Exception {
        // Row D6 — JDK 25 invokeAll(Collection, long, TimeUnit): "when all complete or the timeout
        // expires, whichever happens first. ... Upon return, tasks that have not completed are
        // cancelled."
        CountDownLatch never = new CountDownLatch(1);
        List<Callable<String>> tasks = List.of(() -> {
            never.await();
            return "unreachable";
        }, () -> {
            never.await();
            return "unreachable";
        });
        List<Future<String>> futures = executor.invokeAll(tasks, 300, TimeUnit.MILLISECONDS);
        assertEquals(2, futures.size(), "row D6: one Future per task");
        for (Future<String> future : futures) {
            assertTrue(future.isDone(), "row D6: unfinished tasks must be cancelled, hence done");
            assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS),
                    "row D6: tasks not completed at timeout must be cancelled");
        }
    }

    @Test
    void invokeAllWithTimeoutRejectsNullUnit() {
        // Row D6 — "NullPointerException - if tasks, any of its elements, or unit are null".
        assertThrows(NullPointerException.class,
                () -> executor.invokeAll(List.of(() -> "a"), 1, null), "row D6: null unit");
    }

    @Test
    void invokeAnyReturnsOneSuccessfulResult() throws Exception {
        // Row D7 — JDK 25 invokeAny(Collection): "Executes the given tasks, returning the result of
        // one that has completed successfully (i.e., without throwing an exception), if any do."
        List<Callable<String>> tasks = List.of(() -> {
            throw new IllegalStateException("fails fast");
        }, () -> {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
            return "ok";
        });
        assertEquals("ok", executor.invokeAny(tasks), "row D7: must return a successful result");
    }

    @Test
    void invokeAnyRejectsEmptyCollection() {
        // Row D7 — "IllegalArgumentException - if tasks is empty".
        assertThrows(IllegalArgumentException.class,
                () -> executor.invokeAny(Collections.emptyList()), "row D7: empty collection");
    }

    @Test
    void invokeAnyThrowsExecutionExceptionWhenNoTaskSucceeds() {
        // Row D7 — "ExecutionException - if no task successfully completes".
        List<Callable<String>> tasks = List.of(() -> {
            throw new IllegalStateException("a");
        }, () -> {
            throw new IllegalStateException("b");
        });
        assertThrows(ExecutionException.class, () -> executor.invokeAny(tasks),
                "row D7: no successful task");
    }

    @Test
    void invokeAnyRejectsNullCollectionAndNullElement() {
        // Row D7 — "NullPointerException - if tasks or any element task subject to execution is
        // null". The null element is placed first so it is deterministically subject to execution.
        assertThrows(NullPointerException.class, () -> executor.invokeAny(null), "row D7: null collection");
        assertThrows(NullPointerException.class,
                () -> executor.invokeAny(Arrays.asList(null, () -> "a")), "row D7: null element");
    }

    @Test
    void invokeAnyWithTimeoutThrowsTimeoutExceptionAndCancelsUnfinished() throws Exception {
        // Row D8 — JDK 25 invokeAny(Collection, long, TimeUnit): "TimeoutException - if the given
        // timeout elapses before any task successfully completes." "Upon normal or exceptional
        // return, tasks that have not completed are cancelled."
        // Row G4 — taskAborted: "Called when a task's Future has been cancelled anytime during the
        // life of a task", with "CancellationException if the task was cancelled".
        CountDownLatch never = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        java.util.concurrent.atomic.AtomicInteger interrupted = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger exited = new java.util.concurrent.atomic.AtomicInteger();
        List<Callable<String>> tasks = List.of(
                new ManagedCallable<>(() -> {
                    try {
                        never.await();
                        return "unreachable";
                    } catch (InterruptedException e) {
                        interrupted.incrementAndGet();
                        throw e;
                    } finally {
                        exited.incrementAndGet();
                    }
                }, listener, Map.of()),
                new ManagedCallable<>(() -> {
                    try {
                        never.await();
                        return "unreachable";
                    } catch (InterruptedException e) {
                        interrupted.incrementAndGet();
                        throw e;
                    } finally {
                        exited.incrementAndGet();
                    }
                }, listener, Map.of()));
        assertThrows(TimeoutException.class, () -> executor.invokeAny(tasks, 300, TimeUnit.MILLISECONDS),
                "row D8: timeout must elapse before any success");
        // The unfinished tasks must have been cancelled (row D8); their listeners must see
        // taskAborted with a CancellationException (row G4). Collect what actually arrives for
        // diagnostics; the assertion itself is unchanged.
        List<String> observed = new ArrayList<>();
        int aborts = 0;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline && aborts < 2) {
            Invocation invocation = listener.pollOrNull(500);
            if (invocation == null) {
                continue;
            }
            observed.add(invocation.event() + (invocation.exception() != null
                    ? "(" + invocation.exception().getClass().getSimpleName() + ")" : ""));
            if (invocation.event() == Event.ABORTED) {
                aborts++;
                assertTrue(invocation.exception() instanceof CancellationException,
                        "row G4: taskAborted exception must be a CancellationException, got "
                                + invocation.exception());
            }
        }
        assertEquals(2, aborts,
                "row D8/G4: both unfinished tasks must be cancelled and their listeners invoked"
                        + " (observed events: " + observed + ", tasks interrupted: " + interrupted.get()
                        + ", tasks exited: " + exited.get() + ")");
    }

    @Test
    void invokeAnyWithTimeoutRejectsNullArguments() {
        // Row D8 — "NullPointerException - if tasks, or unit, or any element task subject to
        // execution is null".
        assertThrows(NullPointerException.class, () -> executor.invokeAny(null, 1, TimeUnit.SECONDS),
                "row D8: null collection");
        assertThrows(NullPointerException.class,
                () -> executor.invokeAny(List.of(() -> "a"), 1, null), "row D8: null unit");
    }
}
