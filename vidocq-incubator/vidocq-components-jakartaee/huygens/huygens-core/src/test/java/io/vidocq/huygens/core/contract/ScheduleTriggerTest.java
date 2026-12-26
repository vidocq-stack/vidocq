package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import jakarta.enterprise.concurrent.CronTrigger;
import jakarta.enterprise.concurrent.LastExecution;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.SkippedException;

import io.vidocq.huygens.core.contract.ContractSupport.Event;
import io.vidocq.huygens.core.contract.ContractSupport.Invocation;
import io.vidocq.huygens.core.contract.ContractSupport.ManagedRunnable;
import io.vidocq.huygens.core.contract.ContractSupport.OneShotTrigger;
import io.vidocq.huygens.core.contract.ContractSupport.RecordingListener;

/**
 * Contract tests for {@code ManagedScheduledExecutorService.schedule(task, Trigger)} and the
 * {@code Trigger} / {@code ZonedTrigger} callback obligations (rows A1–A3, A5, A6, E1, E4–E7,
 * F1–F3 of AUDIT.md).
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScheduleTriggerTest {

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
    void scheduleRunnableWithTriggerReturnsNullUponCompletion() throws Exception {
        // Row A1 — API Javadoc ManagedScheduledExecutorService.schedule(Runnable, Trigger):
        // "@return a Future representing pending completion of the task, and whose get() method
        //  will return null upon completion."
        CountDownLatch ran = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        OneShotTrigger trigger = new OneShotTrigger(100);
        ScheduledFuture<?> future = executor.schedule(() -> {
            runs.incrementAndGet();
            ran.countDown();
        }, trigger);
        ContractSupport.await(ran, "trigger task to run");
        assertNull(future.get(30, TimeUnit.SECONDS), "row A1: get() must return null upon completion");
        assertTrue(future.isDone(), "row A1/L1: the Future must terminate");
        // Row E3 (reading A): getNextRunTime returned null after the run, so no further execution.
        assertTrue(trigger.firstCall.await(30, TimeUnit.SECONDS), "trigger must have been invoked");
        ContractSupport.stillness(400); // negative window: ~4x the delay, no further run may happen
        assertEquals(1, runs.get(), "row E3: a null next run time must stop the repetition");
    }

    @Test
    void scheduleCallableWithTriggerReturnsResult() throws Exception {
        // Row A2 — API Javadoc schedule(Callable, Trigger):
        // "@return a ScheduledFuture that can be used to extract result or cancel."
        OneShotTrigger trigger = new OneShotTrigger(100);
        ScheduledFuture<String> future = executor.schedule(() -> "result", trigger);
        assertEquals("result", future.get(30, TimeUnit.SECONDS), "row A2: get() must return the call() result");
        assertTrue(future.isDone(), "row L1: the Future must terminate");
    }

    @Test
    void scheduleNullCommandThrowsNPE() {
        // Row A1 — "@throws java.lang.NullPointerException if command is null."
        OneShotTrigger trigger = new OneShotTrigger(100);
        assertThrows(NullPointerException.class, () -> executor.schedule((Runnable) null, trigger),
                "row A1: null command must throw NPE");
    }

    @Test
    void scheduleNullCallableThrowsNPE() {
        // Row A2 — "@throws java.lang.NullPointerException if callable is null."
        OneShotTrigger trigger = new OneShotTrigger(100);
        assertThrows(NullPointerException.class, () -> executor.schedule((java.util.concurrent.Callable<Object>) null, trigger),
                "row A2: null callable must throw NPE");
    }

    @Test
    void firstTriggerCallReceivesNullLastExecutionAndScheduleInvocationTime() throws Exception {
        // Row E1 — API Javadoc Trigger.getNextRunTime:
        // "@param lastExecutionInfo ... This value will be null if the task has not yet run."
        // "@param taskScheduledTime the date/time at which the ManagedScheduledExecutorService.schedule
        //  method was invoked to schedule the task."
        OneShotTrigger trigger = new OneShotTrigger(100);
        long before = System.currentTimeMillis();
        CountDownLatch ran = new CountDownLatch(1);
        ScheduledFuture<?> future = executor.schedule(ran::countDown, trigger);
        long after = System.currentTimeMillis();
        assertTrue(trigger.firstCall.await(30, TimeUnit.SECONDS), "row E1: getNextRunTime must be invoked");
        assertNull(trigger.lastExecutions.get(0),
                "row E1: lastExecutionInfo must be null before the task has run");
        Date scheduledTime = trigger.taskScheduledTimes.get(0);
        // Loose bracket (1 s tolerance for clock granularity): the value must be the schedule()
        // invocation time, not the trigger call time or an unrelated date.
        assertTrue(scheduledTime.getTime() >= before - 1000 && scheduledTime.getTime() <= after + 1000,
                "row E1: taskScheduledTime must be the schedule() invocation time, got " + scheduledTime
                        + " (bracket [" + before + ", " + after + "])");
        ContractSupport.await(ran, "task to run");
        future.get(30, TimeUnit.SECONDS);
    }

    @Test
    void skipRunTrueSkipsTheRunAndFutureResultIsSkippedException() throws Exception {
        // Row E4 — API Javadoc Trigger.skipRun:
        // "@return true if the task should be skipped and rescheduled."
        // "Once this task is skipped, the state of its Future's result will throw a SkippedException."
        // The container must consult skipRun before a run: the method exists for the container to
        // ask whether "this run instance should be skipped".
        AtomicInteger runs = new AtomicInteger();
        OneShotTrigger trigger = new OneShotTrigger(100);
        trigger.skip = true;
        ScheduledFuture<?> future = executor.schedule(runs::incrementAndGet, trigger);
        ContractSupport.awaitTrue(future::isDone, "skipped task Future to terminate (row L1)");
        assertTrue(trigger.skipCalls.get() >= 1,
                "row E4: the container must invoke skipRun before a run (skipRun calls: "
                        + trigger.skipCalls.get() + ", task runs: " + runs.get() + ")");
        assertThrows(SkippedException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row E4: a skipped run must make Future.get() throw SkippedException"
                        + " (skipRun calls: " + trigger.skipCalls.get() + ", task runs: " + runs.get() + ")");
        assertEquals(0, runs.get(), "row E4: a skipped run must not execute the task");
    }

    @Test
    void skipRunUncheckedExceptionIsWrappedInSkippedException() {
        // Row E5 — API Javadoc Trigger.skipRun: "Unchecked exceptions will be wrapped in a
        // SkippedException." SkippedException javadoc: "Use the Throwable#getCause() method to
        // determine if an unchecked exception was thrown from the Trigger."
        OneShotTrigger trigger = new OneShotTrigger(100);
        IllegalStateException boom = new IllegalStateException("skip boom");
        trigger.skipFailure = boom;
        ScheduledFuture<?> future = executor.schedule(() -> {
        }, trigger);
        ContractSupport.awaitTrue(future::isDone, "Future to terminate after skipRun failure (row L1)");
        assertTrue(trigger.skipCalls.get() >= 1,
                "row E5: the container must invoke skipRun before a run (skipRun calls: "
                        + trigger.skipCalls.get() + ")");
        SkippedException skipped = assertThrows(SkippedException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row E5: an unchecked exception from skipRun must surface as SkippedException"
                        + " (skipRun calls: " + trigger.skipCalls.get() + ")");
        assertSame(boom, skipped.getCause(),
                "row E5: SkippedException.getCause() must return the exception thrown from the Trigger");
    }

    @Test
    void slowTriggerDelaysExecutionUntilItReturns() throws Exception {
        // Row E1 + audit mandate (slow callback): the next execution starts after the date/time
        // returned by getNextRunTime; a slow trigger must delay the run, not lose it.
        OneShotTrigger trigger = new OneShotTrigger(100);
        CountDownLatch gate = new CountDownLatch(1);
        trigger.gate = gate;
        CountDownLatch ran = new CountDownLatch(1);
        Thread submitter = new Thread(() -> executor.schedule(ran::countDown, trigger));
        submitter.start();
        assertTrue(trigger.firstCall.await(30, TimeUnit.SECONDS), "trigger must be invoked");
        assertEquals(1, ran.getCount(), "slow callback: the task must not run while getNextRunTime is blocked");
        gate.countDown();
        ContractSupport.await(ran, "task to run after the slow trigger returns");
        submitter.join(30_000);
    }

    @Test
    void reentrantSubmitFromRunningTask() throws Exception {
        // Audit mandate (reentrant call from a callback): a running task may submit a nested task
        // to the same executor; the nested task must run (no deadlock).
        CountDownLatch nestedRan = new CountDownLatch(1);
        CountDownLatch outerDone = new CountDownLatch(1);
        executor.execute(() -> {
            try {
                executor.execute(nestedRan::countDown);
                ContractSupport.await(nestedRan, "nested task submitted reentrantly from a running task");
            } finally {
                outerDone.countDown();
            }
        });
        ContractSupport.await(outerDone, "outer task to complete");
    }

    @Test
    void listenerEventsOnTriggerTaskFollowTheLifecycleTable() throws Exception {
        // Row A5 — API Javadoc ManagedScheduledExecutorService, Task Lifecycle table:
        // submit() -> taskSubmitted -> Submitted; about to call run() -> taskStarting -> Started;
        // exit run() -> taskDone.
        RecordingListener listener = new RecordingListener();
        CountDownLatch ran = new CountDownLatch(1);
        ManagedRunnable task = new ManagedRunnable(ran::countDown, listener, Map.of());
        OneShotTrigger trigger = new OneShotTrigger(100);
        ScheduledFuture<?> future = executor.schedule(task, trigger);
        Invocation submitted = listener.poll("taskSubmitted");
        assertSame(Event.SUBMITTED, submitted.event(), "row A5: first event must be taskSubmitted");
        assertSame(future, submitted.future(), "row G1: listener receives the Future created at submission");
        assertSame(executor, submitted.executor(), "row G1: listener receives the submitting executor");
        assertSame(task, submitted.task(), "row G1: listener receives the submitted task");
        assertSame(Event.STARTING, listener.poll("taskStarting").event(), "row A5: then taskStarting");
        Invocation done = listener.poll("taskDone");
        assertSame(Event.DONE, done.event(), "row A5: then taskDone");
        assertNull(done.exception(), "row G3: exception must be null on successful completion");
        ContractSupport.await(ran, "task to run");
        future.get(30, TimeUnit.SECONDS);
    }

    @Test
    void zonedTriggerCallbacksAreInvoked() throws Exception {
        // Rows F1/F2 — API Javadoc ZonedTrigger: getNextRunTime(LastExecution, ZonedDateTime) and
        // skipRun(LastExecution, ZonedDateTime) are the callbacks of a ZonedTrigger; a
        // ManagedScheduledExecutorService must drive a ZonedTrigger (CronTrigger here) through them.
        AtomicInteger zonedNextCalls = new AtomicInteger();
        AtomicInteger zonedSkipCalls = new AtomicInteger();
        CronTrigger cron = new CronTrigger("* * * * * *", ZoneId.of("UTC")) {
            @Override
            public ZonedDateTime getNextRunTime(LastExecution lastExecutionInfo, ZonedDateTime taskScheduledTime) {
                zonedNextCalls.incrementAndGet();
                return super.getNextRunTime(lastExecutionInfo, taskScheduledTime);
            }

            @Override
            public boolean skipRun(LastExecution lastExecutionInfo, ZonedDateTime scheduledRunTime) {
                zonedSkipCalls.incrementAndGet();
                return false;
            }
        };
        CountDownLatch ran = new CountDownLatch(1);
        ScheduledFuture<?> future = executor.schedule(ran::countDown, cron);
        ContractSupport.await(ran, "cron-triggered task to run");
        assertTrue(zonedNextCalls.get() >= 1,
                "row F1: getNextRunTime(LastExecution, ZonedDateTime) must be invoked for a ZonedTrigger");
        assertTrue(zonedSkipCalls.get() >= 1,
                "row F2: skipRun(LastExecution, ZonedDateTime) must be invoked before a run");
        future.cancel(false);
    }

    @Test
    void getNextRunTimeUncheckedExceptionStillTerminatesTheFuture() {
        // Row E7 — the contract is silent on the consequence of an unchecked exception thrown from
        // getNextRunTime (only skipRun is covered by the SkippedException javadoc). No red assertion
        // on the consequence; only invariant L1 is checked: if a Future is returned, it must
        // eventually terminate.
        jakarta.enterprise.concurrent.Trigger trigger = new jakarta.enterprise.concurrent.Trigger() {
            @Override
            public Date getNextRunTime(LastExecution lastExecutionInfo, Date taskScheduledTime) {
                throw new IllegalStateException("next boom");
            }

            @Override
            public boolean skipRun(LastExecution lastExecutionInfo, Date scheduledRunTime) {
                return false;
            }
        };
        ScheduledFuture<?> future;
        try {
            future = executor.schedule(() -> {
            }, trigger);
        } catch (RuntimeException propagated) {
            // Contract silent: propagating out of schedule() is not asserted against.
            return;
        }
        ContractSupport.awaitTrue(future::isDone,
                "row L1: a Future returned after a trigger failure must eventually terminate");
    }

    @Test
    void taskExceptionSurfacesAsExecutionException() {
        // Row A3 — API Javadoc ManagedScheduledExecutorService: a task that fails completes its
        // Future exceptionally; JDK 25 Future.get(): "ExecutionException - if the computation threw
        // an exception".
        IllegalStateException boom = new IllegalStateException("task boom");
        OneShotTrigger trigger = new OneShotTrigger(100);
        ScheduledFuture<?> future = executor.schedule(() -> {
            throw boom;
        }, trigger);
        ExecutionException ee = assertThrows(ExecutionException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row A3/I1: a failing task must make get() throw ExecutionException");
        assertSame(boom, ee.getCause(), "row I1: ExecutionException must hold the task exception as cause");
        assertTrue(future.isDone(), "row I5: isDone() must be true after exceptional completion");
    }
}
