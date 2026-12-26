package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedTask;
import jakarta.enterprise.concurrent.ManagedTaskListener;

import io.vidocq.huygens.core.contract.ContractSupport.Event;
import io.vidocq.huygens.core.contract.ContractSupport.Invocation;
import io.vidocq.huygens.core.contract.ContractSupport.ManagedRunnable;
import io.vidocq.huygens.core.contract.ContractSupport.RecordingListener;

/**
 * Contract tests for {@link ManagedTaskListener} (rows G1–G8, H1, A5 of AUDIT.md).
 * Citations: API Javadoc jakarta.enterprise.concurrent.ManagedTaskListener (method contracts and
 * state tables A–D) and ManagedTask.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ListenerTest {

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
    void normalFlowInvokesListenersInOrderWithContractArguments() throws Exception {
        // Rows G1/G2/G3 + H1 — API Javadoc ManagedTaskListener state table A:
        // submit() -> taskSubmitted -> Submitted; about to call run() -> taskStarting -> Started;
        // exit run() -> taskDone -> Done.
        // "@param future the Future instance that was created when the task was submitted."
        // "@param executor the executor used to run the associated Future."
        // "@param task the task that was submitted."
        // Row H1 — the listener is registered through ManagedTask.getManagedTaskListener().
        RecordingListener listener = new RecordingListener();
        CountDownLatch ran = new CountDownLatch(1);
        ManagedRunnable task = new ManagedRunnable(ran::countDown, listener, Map.of());
        Future<?> future = executor.submit(task);
        Invocation submitted = listener.poll("taskSubmitted");
        assertSame(Event.SUBMITTED, submitted.event(), "row G1: first event is taskSubmitted");
        assertSame(future, submitted.future(), "row G1: the Future created at submission");
        assertSame(executor, submitted.executor(), "row G1: the executor used to run the Future");
        assertSame(task, submitted.task(), "row G1: the submitted task");
        assertSame(Event.STARTING, listener.poll("taskStarting").event(), "row G2: then taskStarting");
        Invocation done = listener.poll("taskDone");
        assertSame(Event.DONE, done.event(), "row G3: then taskDone");
        assertNull(done.exception(), "row G3: 'if not null, the exception that caused the task to fail'");
        ContractSupport.await(ran, "task to run");
        future.get(30, TimeUnit.SECONDS);
        assertNull(listener.pollOrNull(300), "row G5: at-most-once, no duplicate event");
    }

    @Test
    void taskDoesNotStartUntilTaskSubmittedCompletes() throws Exception {
        // Row G1 — "The task will not enter the starting state until the taskSubmitted listener has
        // completed."
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch submittedEntered = new CountDownLatch(1);
        CountDownLatch ran = new CountDownLatch(1);
        ManagedTaskListener blockingListener = new ManagedTaskListener() {
            @Override
            public void taskSubmitted(Future<?> future, ManagedExecutorService ex, Object task) {
                submittedEntered.countDown();
                try {
                    gate.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void taskStarting(Future<?> future, ManagedExecutorService ex, Object task) {
            }

            @Override
            public void taskDone(Future<?> future, ManagedExecutorService ex, Object task, Throwable exception) {
            }

            @Override
            public void taskAborted(Future<?> future, ManagedExecutorService ex, Object task, Throwable exception) {
            }
        };
        ManagedRunnable task = new ManagedRunnable(ran::countDown, blockingListener, Map.of());
        // "This method may be called from the same thread that the task was submitted with": submit
        // from a spawned thread so the test can observe the blocked listener either way.
        Thread submitter = new Thread(() -> executor.submit(task));
        submitter.start();
        ContractSupport.await(submittedEntered, "taskSubmitted to be entered");
        assertEquals(1, ran.getCount(), "row G1: the task must not start while taskSubmitted is blocked");
        gate.countDown();
        ContractSupport.await(ran, "task to run after taskSubmitted completes");
        submitter.join(30_000);
    }

    @Test
    void taskDoneReceivesTheTaskException() throws Exception {
        // Row G3 — "Called when a submitted task has completed running, either successfully or
        // failed due to any exception thrown from the task ..." "@param exception if not null, the
        // exception that caused the task to fail."
        RecordingListener listener = new RecordingListener();
        IllegalStateException boom = new IllegalStateException("listener boom");
        ManagedRunnable task = new ManagedRunnable(() -> {
            throw boom;
        }, listener, Map.of());
        Future<?> future = executor.submit(task);
        assertSame(Event.SUBMITTED, listener.poll("taskSubmitted").event(), "row G1");
        assertSame(Event.STARTING, listener.poll("taskStarting").event(), "row G2");
        Invocation done = listener.poll("taskDone");
        assertSame(Event.DONE, done.event(), "row G3");
        assertSame(boom, done.exception(), "row G3: exception must be the one that caused the failure");
        assertThrows(java.util.concurrent.ExecutionException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row I1: the Future must also fail");
    }

    @Test
    void cancelAfterSubmittedButBeforeStartedFollowsTableC() throws Exception {
        // Row G7 — API Javadoc ManagedTaskListener state table C: "The task is cancelled or aborted
        // after submitted, but before started": taskSubmitted -> taskAborted -> taskDone.
        // A delayed schedule keeps the task deterministically in the submitted-not-started state.
        RecordingListener listener = new RecordingListener();
        CountDownLatch ran = new CountDownLatch(1);
        ManagedRunnable task = new ManagedRunnable(ran::countDown, listener, Map.of());
        java.util.concurrent.ScheduledFuture<?> future = executor.schedule(task, 10, TimeUnit.SECONDS);
        assertSame(Event.SUBMITTED, listener.poll("taskSubmitted").event(), "row G1");
        assertTrue(future.cancel(false), "row I3: cancel must succeed before the task starts");
        Invocation aborted = listener.poll("taskAborted");
        assertSame(Event.ABORTED, aborted.event(), "row G7: table C expects taskAborted");
        assertTrue(aborted.exception() instanceof CancellationException,
                "row G4: 'CancellationException if the task was cancelled'");
        assertSame(Event.DONE, listener.poll("taskDone").event(), "row G7: table C expects taskDone");
        assertEquals(1, ran.getCount(), "row G7: the task must not have run");
    }

    @Test
    void cancelFromWithinTaskSubmittedFollowsTableB() throws Exception {
        // Row G7 — state table B: "The task is cancelled during taskSubmitted()": taskSubmitted
        // (Future is cancelled) -> taskAborted -> taskDone. Also the audit mandate's reentrant call
        // from a callback: the listener cancels the Future it is given.
        CountDownLatch ran = new CountDownLatch(1);
        AtomicInteger abortedCount = new AtomicInteger();
        CountDownLatch abortedLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(1);
        ManagedTaskListener cancellingListener = new ManagedTaskListener() {
            @Override
            public void taskSubmitted(Future<?> future, ManagedExecutorService ex, Object task) {
                future.cancel(false); // reentrant call from the callback
            }

            @Override
            public void taskStarting(Future<?> future, ManagedExecutorService ex, Object task) {
            }

            @Override
            public void taskDone(Future<?> future, ManagedExecutorService ex, Object task, Throwable exception) {
                doneLatch.countDown();
            }

            @Override
            public void taskAborted(Future<?> future, ManagedExecutorService ex, Object task, Throwable exception) {
                abortedCount.incrementAndGet();
                abortedLatch.countDown();
            }
        };
        ManagedRunnable task = new ManagedRunnable(ran::countDown, cancellingListener, Map.of());
        executor.submit(task);
        ContractSupport.await(abortedLatch, "taskAborted after reentrant cancel (table B)");
        ContractSupport.await(doneLatch, "taskDone after taskAborted (table B)");
        assertEquals(1, abortedCount.get(), "row G5: at-most-once invocation of taskAborted");
        assertEquals(1, ran.getCount(), "row G7: a task cancelled during taskSubmitted must not run");
    }

    @Test
    void cancelFromWithinTaskStartingFollowsTableD() throws Exception {
        // Row G7 — state table D: "The task is cancelled when it is starting": taskSubmitted ->
        // taskStarting (Future is cancelled) -> taskAborted -> taskDone. The table does not show
        // run() executing, but does not forbid it either; only the listener sequence is asserted.
        RecordingListener listener = new RecordingListener() {
            @Override
            public void taskStarting(Future<?> future, ManagedExecutorService ex, Object task) {
                super.taskStarting(future, ex, task);
                future.cancel(false); // reentrant cancel from the callback
            }
        };
        ManagedRunnable task = new ManagedRunnable(() -> {
        }, listener, Map.of());
        executor.submit(task);
        assertSame(Event.SUBMITTED, listener.poll("taskSubmitted").event(), "row G1");
        assertSame(Event.STARTING, listener.poll("taskStarting").event(), "row G7: table D");
        Invocation aborted = listener.poll("taskAborted");
        assertSame(Event.ABORTED, aborted.event(), "row G7: table D expects taskAborted");
        assertTrue(aborted.exception() instanceof CancellationException, "row G4");
        assertSame(Event.DONE, listener.poll("taskDone").event(), "row G7: table D expects taskDone");
    }

    @Test
    void nullListenerMeansNoNotificationButTheTaskRuns() throws Exception {
        // Row H1 — API Javadoc ManagedTask.getManagedTaskListener(): "@return The
        // ManagedTaskListener to receive notification of lifecycle events of this task, or null if
        // it is not necessary to get notified of such events."
        CountDownLatch ran = new CountDownLatch(1);
        ManagedRunnable task = new ManagedRunnable(ran::countDown, null, Map.of());
        Future<?> future = executor.submit(task);
        ContractSupport.await(ran, "task with null listener to run");
        future.get(30, TimeUnit.SECONDS);
    }

    @Test
    void throwingTaskDoneListenerDoesNotBreakTheCompletedFuture() {
        // Row G8 — the contract is silent on the consequence of an exception thrown from a
        // listener method; no red assertion on the consequence. Only invariant L1 is checked: the
        // already-completed Future must still deliver its result.
        ManagedTaskListener throwingListener = new ManagedTaskListener() {
            @Override
            public void taskSubmitted(Future<?> future, ManagedExecutorService ex, Object task) {
            }

            @Override
            public void taskStarting(Future<?> future, ManagedExecutorService ex, Object task) {
            }

            @Override
            public void taskDone(Future<?> future, ManagedExecutorService ex, Object task, Throwable exception) {
                throw new IllegalStateException("listener boom");
            }

            @Override
            public void taskAborted(Future<?> future, ManagedExecutorService ex, Object task, Throwable exception) {
            }
        };
        ManagedRunnable task = new ManagedRunnable(() -> {
        }, throwingListener, Map.of());
        Future<?> future = executor.submit(task);
        try {
            future.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            // Contract silent on listener exceptions; only a never-terminating Future would be red.
        }
        assertTrue(future.isDone(), "row L1: the Future must terminate even if a listener throws");
    }
}
