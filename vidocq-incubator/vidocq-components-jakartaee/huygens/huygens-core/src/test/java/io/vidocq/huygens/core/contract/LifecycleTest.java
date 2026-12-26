package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;

import io.vidocq.huygens.core.contract.ContractSupport.Event;
import io.vidocq.huygens.core.contract.ContractSupport.Invocation;
import io.vidocq.huygens.core.contract.ContractSupport.ManagedRunnable;
import io.vidocq.huygens.core.contract.ContractSupport.RecordingListener;

/**
 * Contract tests for the lifecycle obligations (rows D9–D15 of AUDIT.md).
 * Citations: Jakarta Concurrency Specification 3.1, section 3.2 "ManagedScheduledExecutorService",
 * subsection "Lifecycle" (Jakarta EE Product Provider Requirements), settled by the maintainer
 * (Q3/Q5): application-called lifecycle methods throw IllegalStateException; container-side
 * shutdown goes through the facade and follows the four spec steps.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LifecycleTest {

    private final List<ManagedScheduledExecutorService> executors = new ArrayList<>();

    @BeforeEach
    void setUp() {
        executors.clear();
    }

    @AfterEach
    void tearDown() {
        for (ManagedScheduledExecutorService executor : executors) {
            try {
                ContractSupport.shutdown(executor);
            } catch (RuntimeException alreadyShutdown) {
                // Container-side shutdown may be idempotent or not; the contract is silent.
            }
        }
        executors.clear();
    }

    private ManagedScheduledExecutorService newExecutor() {
        ManagedScheduledExecutorService executor = ContractSupport.newExecutor();
        executors.add(executor);
        return executor;
    }

    @Test
    void shutdownThrowsIllegalStateException() {
        // Row D9 — Spec 3.1 §3.2 Lifecycle: "All lifecycle operations on the
        // ManagedScheduledExecutorService interface will throw a java.lang.IllegalStateException
        // exception. This includes ... shutdown() ..." (reading settled by the maintainer, Q5).
        assertThrows(IllegalStateException.class, () -> newExecutor().shutdown(), "row D9: shutdown()");
    }

    @Test
    void shutdownNowThrowsIllegalStateException() {
        // Row D10 — same spec citation, "shutdownNow()".
        assertThrows(IllegalStateException.class, () -> newExecutor().shutdownNow(), "row D10: shutdownNow()");
    }

    @Test
    void isShutdownThrowsIllegalStateException() {
        // Row D11 — same spec citation, "isShutdown()".
        assertThrows(IllegalStateException.class, () -> newExecutor().isShutdown(), "row D11: isShutdown()");
    }

    @Test
    void isTerminatedThrowsIllegalStateException() {
        // Row D11 — same spec citation, "isTerminated()".
        assertThrows(IllegalStateException.class, () -> newExecutor().isTerminated(), "row D11: isTerminated()");
    }

    @Test
    void awaitTerminationThrowsIllegalStateException() {
        // Row D12 — same spec citation, "awaitTermination()".
        assertThrows(IllegalStateException.class,
                () -> newExecutor().awaitTermination(1, TimeUnit.SECONDS), "row D12: awaitTermination()");
    }

    @Test
    void closeThrowsIllegalStateException() {
        // Row D13 — spec citation "All lifecycle operations ... will throw a
        // java.lang.IllegalStateException exception. This includes ..." (non-exhaustive list;
        // reading A settled by the maintainer, Q3): close() is a lifecycle operation.
        ManagedScheduledExecutorService executor = newExecutor();
        assertThrows(IllegalStateException.class, executor::close, "row D13: close()");
    }

    @Test
    void containerShutdownRejectsNewSubmissions() throws Exception {
        // Row D14 step 1 — Spec 3.1 §3.2: "When a ManagedScheduledExecutorService instance is being
        // shutdown by the Jakarta EE Product Provider: 1. All attempts to submit new tasks are
        // rejected." JDK 25 Executor.execute: "RejectedExecutionException - if this task cannot be
        // accepted for execution"; ExecutorService: shutdown "will cause it to reject new tasks".
        ManagedScheduledExecutorService executor = newExecutor();
        ContractSupport.shutdown(executor);
        CountDownLatch ran = new CountDownLatch(1);
        StringBuilder evidence = new StringBuilder();
        try {
            executor.execute(ran::countDown);
            evidence.append("execute accepted; ")
                    .append(ran.await(500, TimeUnit.MILLISECONDS) ? "task RAN after shutdown; " : "task did not run; ");
        } catch (RejectedExecutionException expected) {
            evidence.append("execute rejected with RejectedExecutionException; ");
        } catch (RuntimeException other) {
            evidence.append("execute threw ").append(other.getClass().getSimpleName()).append("; ");
        }
        try {
            executor.submit(() -> "x");
            evidence.append("submit accepted; ");
        } catch (RejectedExecutionException expected) {
            evidence.append("submit rejected with RejectedExecutionException; ");
        } catch (RuntimeException other) {
            evidence.append("submit threw ").append(other.getClass().getSimpleName()).append("; ");
        }
        try {
            executor.schedule(() -> {
            }, 1, TimeUnit.SECONDS);
            evidence.append("schedule accepted.");
        } catch (RejectedExecutionException expected) {
            evidence.append("schedule rejected with RejectedExecutionException.");
        } catch (RuntimeException other) {
            evidence.append("schedule threw ").append(other.getClass().getSimpleName()).append(".");
        }
        assertTrue(evidence.toString().contains("execute rejected with RejectedExecutionException")
                        && evidence.toString().contains("submit rejected with RejectedExecutionException")
                        && evidence.toString().contains("schedule rejected with RejectedExecutionException"),
                "row D14.1: all new submissions must be rejected after container shutdown. Observed: "
                        + evidence);
    }

    @Test
    void containerShutdownCancelsPendingTasksAndInvokesListeners() throws Exception {
        // Row D14 steps 2 and 4 — Spec 3.1 §3.2: "2. All submitted tasks are cancelled if not
        // running. ... 4. All registered ManagedTaskListeners are invoked."
        // Row A3 — "If the task is cancelled, the result for the task is a CancellationException".
        // Row G7 table C (cancelled after submitted but before started): taskAborted -> taskDone.
        ManagedScheduledExecutorService executor = newExecutor();
        RecordingListener listener = new RecordingListener();
        CountDownLatch ran = new CountDownLatch(1);
        ManagedRunnable task = new ManagedRunnable(ran::countDown, listener, Map.of());
        ScheduledFuture<?> future = executor.schedule(task, 1, TimeUnit.HOURS);
        assertSame(Event.SUBMITTED, listener.poll("taskSubmitted").event(), "row G1");
        ContractSupport.shutdown(executor);
        List<String> observed = new ArrayList<>();
        Invocation aborted = null;
        Invocation done = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline && (aborted == null || done == null)) {
            Invocation invocation = listener.pollOrNull(500);
            if (invocation == null) {
                continue;
            }
            observed.add(invocation.event() + (invocation.exception() != null
                    ? "(" + invocation.exception().getClass().getSimpleName() + ")" : ""));
            if (invocation.event() == Event.ABORTED && aborted == null) {
                aborted = invocation;
            }
            if (invocation.event() == Event.DONE && done == null) {
                done = invocation;
            }
        }
        assertTrue(aborted != null,
                "row D14.4/G4: the registered listener must be invoked at shutdown (taskAborted)."
                        + " Observed events: " + observed + ", future done: " + future.isDone()
                        + ", cancelled: " + future.isCancelled());
        assertTrue(aborted.exception() instanceof CancellationException,
                "row G4: a task cancelled at shutdown aborts with CancellationException, got "
                        + aborted.exception());
        assertTrue(done != null, "row D14.4/G7: taskDone must be invoked. Observed events: " + observed);
        assertTrue(future.isDone(), "row D14.2/L1: the pending task's Future must terminate");
        assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row D14.2/A3: a task cancelled at shutdown throws CancellationException");
        assertEquals(1, ran.getCount(), "row D14.2: a pending task cancelled at shutdown must not run");
    }

    @Test
    void containerShutdownInterruptsRunningTasks() throws Exception {
        // Row D14 step 3 — Spec 3.1 §3.2: "3. All running task threads are interrupted."
        ManagedScheduledExecutorService executor = newExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicBoolean sawInterrupt = new AtomicBoolean();
        java.util.concurrent.Future<?> future = executor.submit(() -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                sawInterrupt.set(true);
                interrupted.countDown();
            }
        });
        ContractSupport.await(started, "task to be running");
        ContractSupport.shutdown(executor);
        boolean interruptedInTime = false;
        try {
            interruptedInTime = interrupted.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertTrue(interruptedInTime && sawInterrupt.get(),
                "row D14.3: the running thread must be interrupted at shutdown"
                        + " (future done: " + future.isDone() + ", cancelled: " + future.isCancelled() + ")");
    }

    @Test
    void nothingRunsAfterContainerShutdown() throws Exception {
        // Row L2 — audit invariant: "nothing survives the container shutdown (threads, tasks)".
        // Spec 3.1 §3.2 steps 1–3: new submissions rejected, pending tasks cancelled, running
        // threads interrupted — so no task execution may occur after shutdown.
        ManagedScheduledExecutorService executor = newExecutor();
        java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
        CountDownLatch twoRuns = new CountDownLatch(2);
        ScheduledFuture<?> periodic = executor.scheduleAtFixedRate(() -> {
            runs.incrementAndGet();
            twoRuns.countDown();
        }, 0, 100, TimeUnit.MILLISECONDS);
        ContractSupport.await(twoRuns, "periodic task to be running");
        ContractSupport.shutdown(executor);
        ContractSupport.awaitTrue(periodic::isDone, "periodic Future to terminate at shutdown (row L1)");
        int runsAtShutdown = runs.get();
        ContractSupport.stillness(500); // ~5 periods: no execution may occur after shutdown
        assertEquals(runsAtShutdown, runs.get(), "row L2: no task may run after container shutdown");
    }
}
