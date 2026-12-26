package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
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
import io.vidocq.huygens.core.contract.ContractSupport.OneShotTrigger;
import io.vidocq.huygens.core.contract.ContractSupport.RecordingListener;

/**
 * Contract tests for {@code Future.cancel(boolean)} before, during and after execution
 * (rows I3, I4, G7 of AUDIT.md). Citations: JDK 25 Javadoc java.util.concurrent.Future; API
 * Javadoc ManagedTaskListener state tables B/C/D.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CancelTest {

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
    void cancelBeforeExecutionMeansTheTaskNeverRuns() throws Exception {
        // Row I3 — JDK 25 Future.cancel: "if this task has not started when cancel is called, this
        // task should never run." Return: "true otherwise".
        CountDownLatch ran = new CountDownLatch(1);
        ScheduledFuture<?> future = executor.schedule(ran::countDown, 10, TimeUnit.SECONDS);
        assertTrue(future.cancel(false), "row I3: cancelling a pending task must return true");
        ContractSupport.stillness(300);
        assertEquals(1, ran.getCount(), "row I3: a task cancelled before start must never run");
        assertTrue(future.isCancelled(), "row I4: isCancelled() must be true");
        assertTrue(future.isDone(), "row I5: isDone() must be true");
        assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row I1: get() must throw CancellationException");
    }

    @Test
    void cancelDuringExecutionWithMayInterruptInterruptsTheThread() throws Exception {
        // Row I3 — "If the task has already started, then the mayInterruptIfRunning parameter
        // determines whether the thread executing this task (when known by the implementation) is
        // interrupted in an attempt to stop the task."
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicBoolean sawInterrupt = new AtomicBoolean();
        Future<?> future = executor.submit(() -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                sawInterrupt.set(true);
                interrupted.countDown();
            }
        });
        ContractSupport.await(started, "task to start");
        assertTrue(future.cancel(true), "row I3: cancelling a running task must return true");
        ContractSupport.await(interrupted, "running thread to be interrupted");
        assertTrue(sawInterrupt.get(), "row I3: mayInterruptIfRunning=true must interrupt the thread");
        assertTrue(future.isCancelled(), "row I4: isCancelled() must be true");
    }

    @Test
    void cancelDuringExecutionWithoutMayInterruptLetTheTaskComplete() throws Exception {
        // Row I3 — mayInterruptIfRunning=false: "in-progress tasks are allowed to complete".
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean sawInterrupt = new AtomicBoolean();
        Future<String> future = executor.submit(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                sawInterrupt.set(true);
            }
            finished.countDown();
            return "completed";
        });
        ContractSupport.await(started, "task to start");
        assertTrue(future.cancel(false), "row I3: cancelling a running task must return true");
        ContractSupport.stillness(300);
        assertFalse(sawInterrupt.get(), "row I3: mayInterruptIfRunning=false must not interrupt");
        release.countDown();
        ContractSupport.await(finished, "task to be allowed to complete");
        assertTrue(future.isCancelled(), "row I4: the Future was cancelled");
        assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row I1: a cancelled Future throws CancellationException from get()");
    }

    @Test
    void cancelAfterExecutionReturnsFalse() throws Exception {
        // Row I3 — "false if the task could not be cancelled, typically because it has already
        // completed".
        Future<String> future = executor.submit(() -> "ok");
        assertEquals("ok", future.get(30, TimeUnit.SECONDS));
        assertFalse(future.cancel(true), "row I3: cancel after completion must return false");
        assertFalse(future.isCancelled(), "row I4: not cancelled");
    }

    @Test
    void cancelOfPeriodicTaskStopsRepetitionAndNotifiesListeners() throws Exception {
        // Rows I3 + G4/G7 — cancellation "anytime during the life of a task" (API Javadoc
        // ManagedTaskListener.taskAborted): taskAborted with a CancellationException, then
        // taskDone. Events of in-flight runs may interleave before the abort; the abort itself
        // must arrive and carry a CancellationException.
        RecordingListener listener = new RecordingListener();
        CountDownLatch twoRuns = new CountDownLatch(2);
        java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
        ManagedRunnable task = new ManagedRunnable(() -> {
            runs.incrementAndGet();
            twoRuns.countDown();
        }, listener, Map.of());
        ScheduledFuture<?> future = executor.scheduleAtFixedRate(task, 0, 100, TimeUnit.MILLISECONDS);
        ContractSupport.await(twoRuns, "two periodic runs");
        assertTrue(future.cancel(false), "row I3: cancelling an active periodic task must return true");
        // Poll until the abort arrives (tolerating interleaved events of in-flight runs).
        Invocation aborted = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            Invocation invocation = listener.pollOrNull(500);
            if (invocation == null) {
                continue;
            }
            if (invocation.event() == Event.ABORTED) {
                aborted = invocation;
                break;
            }
        }
        assertTrue(aborted != null,
                "row G4/G7: taskAborted must be invoked on cancel (row G4: 'anytime during the life of a task')");
        assertTrue(aborted.exception() instanceof CancellationException,
                "row G4: the exception argument must be a CancellationException when cancelled, got "
                        + aborted.exception());
        // taskDone must follow the abort (state tables B/C/D pattern).
        Invocation afterAbort = null;
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            Invocation invocation = listener.pollOrNull(500);
            if (invocation == null) {
                continue;
            }
            if (invocation.event() == Event.DONE) {
                afterAbort = invocation;
                break;
            }
        }
        assertTrue(afterAbort != null, "row G7: taskDone must follow taskAborted");
        int runsAtCancel = runs.get();
        ContractSupport.stillness(500); // ~5 periods
        assertEquals(runsAtCancel, runs.get(), "row I3: cancellation must stop the repetition");
    }

    @Test
    void cancelOfTriggerTaskBeforeFirstRunNotifiesListeners() throws Exception {
        // Row G7 — state table C: "The task is cancelled or aborted after submitted, but before
        // started": taskSubmitted -> taskAborted -> taskDone; the task never runs.
        RecordingListener listener = new RecordingListener();
        CountDownLatch ran = new CountDownLatch(1);
        ManagedRunnable task = new ManagedRunnable(ran::countDown, listener, Map.of());
        OneShotTrigger trigger = new OneShotTrigger(10_000);
        ScheduledFuture<?> future = executor.schedule(task, trigger);
        assertSame(Event.SUBMITTED, listener.poll("taskSubmitted").event(), "row G1");
        assertTrue(future.cancel(false), "row I3: cancelling a pending trigger task must return true");
        Invocation aborted = listener.poll("taskAborted");
        assertSame(Event.ABORTED, aborted.event(), "row G7: taskAborted must be invoked");
        assertTrue(aborted.exception() instanceof CancellationException,
                "row G4: CancellationException for a cancelled task");
        assertSame(Event.DONE, listener.poll("taskDone").event(), "row G7: taskDone must follow");
        assertEquals(1, ran.getCount(), "row G7: the task must not have run");
        assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS), "row I1");
    }
}
