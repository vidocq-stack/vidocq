package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;

/**
 * Contract tests for the {@code Future} methods of the returned futures (rows I1–I9, A3 of
 * AUDIT.md). Citations: JDK 25 Javadoc, java.util.concurrent.Future; API Javadoc
 * ManagedScheduledExecutorService for row A3.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FutureContractTest {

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
    void getWaitsAndReturnsTheResult() throws Exception {
        // Row I1 — JDK 25 Future.get(): "Waits if necessary for the computation to complete, and
        // then retrieves its result."
        CountDownLatch release = new CountDownLatch(1);
        Future<String> future = executor.submit(() -> {
            release.await();
            return "late";
        });
        assertFalse(future.isDone(), "row I5: not done while the task is blocked");
        release.countDown();
        assertEquals("late", future.get(30, TimeUnit.SECONDS), "row I1: get() must wait and return the result");
    }

    @Test
    void getThrowsExecutionExceptionHoldingTheTaskException() {
        // Row I1 — "ExecutionException - if the computation threw an exception".
        IllegalStateException boom = new IllegalStateException("boom");
        Future<String> future = executor.submit(() -> {
            throw boom;
        });
        ExecutionException ee = assertThrows(ExecutionException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row I1: failing task");
        assertSame(boom, ee.getCause(), "row I1: the cause must be the task exception");
    }

    @Test
    void getAfterCancellationThrowsCancellationException() throws Exception {
        // Row I1 — "CancellationException - if the computation was cancelled".
        // Row A3 — API Javadoc ManagedScheduledExecutorService: "If the task is cancelled, the
        // result for the task is a CancellationException exception."
        CountDownLatch never = new CountDownLatch(1);
        Future<String> future = executor.submit(() -> {
            never.await();
            return "unreachable";
        });
        assertTrue(future.cancel(true), "row I3: cancelling a running task must return true");
        assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row I1/A3: cancelled task");
    }

    @Test
    void getWithTimeoutThrowsTimeoutExceptionWhenNotComplete() {
        // Row I2 — JDK 25 Future.get(long, TimeUnit): "TimeoutException - if the wait timed out".
        CountDownLatch never = new CountDownLatch(1);
        Future<String> future = executor.submit(() -> {
            never.await();
            return "unreachable";
        });
        try {
            assertThrows(TimeoutException.class, () -> future.get(200, TimeUnit.MILLISECONDS),
                    "row I2: pending task");
        } finally {
            future.cancel(true);
        }
    }

    @Test
    void getWithNegativeTimeoutDoesNotWait() {
        // Row I2 — boundary (negative): "Waits if necessary for at most the given time"; a negative
        // timeout elapses immediately, so a pending task yields TimeoutException.
        CountDownLatch never = new CountDownLatch(1);
        Future<String> future = executor.submit(() -> {
            never.await();
            return "unreachable";
        });
        try {
            assertThrows(TimeoutException.class, () -> future.get(-1, TimeUnit.SECONDS),
                    "row I2: negative timeout must not wait");
        } finally {
            future.cancel(true);
        }
    }

    @Test
    void getWithHugeTimeoutWaitsForCompletion() throws Exception {
        // Row I2 — boundary (very large): a huge timeout still returns the result once the task
        // completes.
        CountDownLatch release = new CountDownLatch(1);
        Future<String> future = executor.submit(() -> {
            release.await();
            return "eventually";
        });
        release.countDown();
        assertEquals("eventually", future.get(Long.MAX_VALUE, TimeUnit.NANOSECONDS),
                "row I2: huge timeout must still return the result");
    }

    @Test
    void isDoneIsTrueForEveryCompletionKind() throws Exception {
        // Row I5 — JDK 25 Future.isDone(): "Returns true if this task completed. Completion may be
        // due to normal termination, an exception, or cancellation -- in all of these cases, this
        // method will return true."
        Future<String> normal = executor.submit(() -> "ok");
        assertEquals("ok", normal.get(30, TimeUnit.SECONDS));
        assertTrue(normal.isDone(), "row I5: normal termination");

        Future<String> failed = executor.submit(() -> {
            throw new IllegalStateException("boom");
        });
        assertThrows(ExecutionException.class, () -> failed.get(30, TimeUnit.SECONDS));
        assertTrue(failed.isDone(), "row I5: exceptional termination");

        CountDownLatch never = new CountDownLatch(1);
        Future<String> cancelled = executor.submit(() -> {
            never.await();
            return "unreachable";
        });
        cancelled.cancel(true);
        assertTrue(cancelled.isDone(), "row I5: cancellation");
    }

    @Test
    void isCancelledIsTrueOnlyForCancellation() throws Exception {
        // Row I4 — JDK 25 Future.isCancelled(): "Returns true if this task was cancelled before it
        // completed normally."
        Future<String> normal = executor.submit(() -> "ok");
        normal.get(30, TimeUnit.SECONDS);
        assertFalse(normal.isCancelled(), "row I4: normally completed task is not cancelled");

        Future<String> failed = executor.submit(() -> {
            throw new IllegalStateException("boom");
        });
        assertThrows(ExecutionException.class, () -> failed.get(30, TimeUnit.SECONDS));
        assertFalse(failed.isCancelled(), "row I4: exceptionally completed task is not cancelled");

        CountDownLatch never = new CountDownLatch(1);
        Future<String> cancelled = executor.submit(() -> {
            never.await();
            return "unreachable";
        });
        cancelled.cancel(true);
        assertTrue(cancelled.isCancelled(), "row I4: cancelled task");
    }

    @Test
    void cancelReturnsFalseAfterCompletion() throws Exception {
        // Row I3 — JDK 25 Future.cancel(boolean): "false if the task could not be cancelled,
        // typically because it has already completed; true otherwise."
        Future<String> future = executor.submit(() -> "ok");
        assertEquals("ok", future.get(30, TimeUnit.SECONDS));
        assertFalse(future.cancel(true), "row I3: cancel after completion must return false");
        assertFalse(future.isCancelled(), "row I4: still not cancelled");
    }

    @Test
    void resultNowFollowsTheDefaultContract() throws Exception {
        // Row I6 — JDK 25 Future.resultNow() (default, since 19): "Returns the computed result,
        // without waiting." "IllegalStateException - if the task has not completed or the task did
        // not complete with a result".
        CountDownLatch never = new CountDownLatch(1);
        Future<String> pending = executor.submit(() -> {
            never.await();
            return "unreachable";
        });
        try {
            assertThrows(IllegalStateException.class, pending::resultNow, "row I6: pending task");
        } finally {
            pending.cancel(true);
        }

        Future<String> normal = executor.submit(() -> "ok");
        assertEquals("ok", normal.get(30, TimeUnit.SECONDS));
        assertEquals("ok", normal.resultNow(), "row I6: completed task returns its result");

        Future<String> failed = executor.submit(() -> {
            throw new IllegalStateException("boom");
        });
        assertThrows(ExecutionException.class, () -> failed.get(30, TimeUnit.SECONDS));
        assertThrows(IllegalStateException.class, failed::resultNow,
                "row I6: task did not complete with a result");
    }

    @Test
    void exceptionNowFollowsTheDefaultContract() throws Exception {
        // Row I7 — JDK 25 Future.exceptionNow() (default, since 19): "Returns the exception thrown
        // by the task, without waiting." "IllegalStateException - if the task has not completed,
        // the task completed normally, or the task was cancelled".
        IllegalStateException boom = new IllegalStateException("boom");
        Future<String> failed = executor.submit(() -> {
            throw boom;
        });
        assertThrows(ExecutionException.class, () -> failed.get(30, TimeUnit.SECONDS));
        assertSame(boom, failed.exceptionNow(), "row I7: must return the task exception");

        Future<String> normal = executor.submit(() -> "ok");
        normal.get(30, TimeUnit.SECONDS);
        assertThrows(IllegalStateException.class, normal::exceptionNow,
                "row I7: task completed normally");

        CountDownLatch never = new CountDownLatch(1);
        Future<String> cancelled = executor.submit(() -> {
            never.await();
            return "unreachable";
        });
        cancelled.cancel(true);
        assertThrows(IllegalStateException.class, cancelled::exceptionNow, "row I7: task was cancelled");
    }

    @Test
    void stateReflectsTheComputationState() throws Exception {
        // Row I8 — JDK 25 Future.state() (default, since 19): "Returns the computation state."
        Future<String> normal = executor.submit(() -> "ok");
        assertEquals("ok", normal.get(30, TimeUnit.SECONDS));
        assertSame(Future.State.SUCCESS, normal.state(), "row I8: successful completion");

        Future<String> failed = executor.submit(() -> {
            throw new IllegalStateException("boom");
        });
        assertThrows(ExecutionException.class, () -> failed.get(30, TimeUnit.SECONDS));
        assertSame(Future.State.FAILED, failed.state(), "row I8: exceptional completion");

        CountDownLatch never = new CountDownLatch(1);
        Future<String> cancelled = executor.submit(() -> {
            never.await();
            return "unreachable";
        });
        cancelled.cancel(true);
        assertSame(Future.State.CANCELLED, cancelled.state(), "row I8: cancellation");
    }

    @Test
    void actionsOfTheTaskHappenBeforeGet() throws Exception {
        // Row I9 — JDK 25 Future: "Memory consistency effects: Actions taken by the asynchronous
        // computation happen-before actions following the corresponding Future.get() in another
        // thread."
        AtomicReference<String> visible = new AtomicReference<>("unset");
        Future<String> future = executor.submit(() -> {
            visible.set("set-by-task");
            return "done";
        });
        assertEquals("done", future.get(30, TimeUnit.SECONDS));
        assertEquals("set-by-task", visible.get(),
                "row I9: task actions must be visible after Future.get()");
    }

    @Test
    void getOnRunnableTaskReturnsNull() throws Exception {
        // Row A1/D2 — a Runnable task's Future returns null upon completion.
        CountDownLatch ran = new CountDownLatch(1);
        Future<?> future = executor.submit(ran::countDown);
        ContractSupport.await(ran, "runnable to run");
        assertNull(future.get(30, TimeUnit.SECONDS), "row D2: Runnable task get() returns null");
    }
}
