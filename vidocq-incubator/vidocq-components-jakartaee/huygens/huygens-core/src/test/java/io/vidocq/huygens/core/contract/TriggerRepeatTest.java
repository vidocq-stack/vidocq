package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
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
import jakarta.enterprise.concurrent.ManagedTask;

import io.vidocq.huygens.core.contract.ContractSupport.Event;
import io.vidocq.huygens.core.contract.ContractSupport.FixedRateTrigger;
import io.vidocq.huygens.core.contract.ContractSupport.Invocation;
import io.vidocq.huygens.core.contract.ContractSupport.ManagedCallable;
import io.vidocq.huygens.core.contract.ContractSupport.ManagedRunnable;
import io.vidocq.huygens.core.contract.ContractSupport.RecordingListener;

/**
 * Contract tests for trigger-driven repetition over time (rows A4, A5, E2, E3, E8, K1–K5 of
 * AUDIT.md), with realistic triggers including {@link CronTrigger}.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TriggerRepeatTest {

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
    void subsequentTriggerCallsReceiveLastExecutionWithContractValues() throws Exception {
        // Row E2 — API Javadoc Trigger.getNextRunTime: "This value will be null if the task has not
        // yet run" (so non-null afterwards).
        // Rows K1–K5 — API Javadoc LastExecution: getIdentityName (ManagedTask#IDENTITY_NAME),
        // getResult ("Result of the last execution"), getScheduledStart ("The last time in which
        // task was scheduled to run"), getRunStart ("The last time in which the task started
        // running"), getRunEnd ("The last time in which the task was completed").
        AtomicInteger counter = new AtomicInteger();
        CountDownLatch threeRuns = new CountDownLatch(3);
        RecordingListener listener = new RecordingListener();
        ManagedCallable<String> task = new ManagedCallable<>(() -> {
            int n = counter.incrementAndGet();
            threeRuns.countDown();
            return "result-" + n;
        }, listener, Map.of(ManagedTask.IDENTITY_NAME, "repeat-task"));
        FixedRateTrigger trigger = new FixedRateTrigger(100, 3);
        ScheduledFuture<String> future = executor.schedule(task, trigger);
        ContractSupport.await(threeRuns, "three trigger-driven runs");
        ContractSupport.awaitTrue(future::isDone, "Future to terminate when the trigger returns null (row L1)");

        assertNull(trigger.lastExecutions.get(0), "row E2: first call must receive null");
        LastExecution afterRun1 = trigger.lastExecutions.get(1);
        assertNotNull(afterRun1, "row E2: second call must receive a non-null LastExecution");
        assertEquals("repeat-task", afterRun1.getIdentityName(),
                "row K1: getIdentityName() must return the ManagedTask IDENTITY_NAME property");
        assertEquals("result-1", afterRun1.getResult(),
                "row K2: getResult() must return the result of the last execution");
        Date firstFireTime = trigger.returnedTimes.get(0);
        assertNotNull(firstFireTime, "fixture: first fire time recorded");
        assertEquals(firstFireTime, afterRun1.getScheduledStart(),
                "row K3: getScheduledStart() must be the time the last execution was scheduled to run");
        assertNotNull(afterRun1.getRunStart(), "row K4: getRunStart() must be non-null after a completed run");
        assertNotNull(afterRun1.getRunEnd(), "row K5: getRunEnd() must be non-null after a completed run");
        assertFalse(afterRun1.getRunEnd().before(afterRun1.getRunStart()),
                "row K4/K5: run end must not precede run start");
        assertEquals(3, counter.get(), "row E3: exactly maxFires runs must happen");
    }

    @Test
    void futureRepresentCurrentInstanceWhileRepetitionContinues() throws Exception {
        // Row A4 — API Javadoc ManagedScheduledExecutorService: "The result of the Future will be
        // represented by the currently scheduled or running instance of the task. Future and past
        // executions of the task are not represented by the Future."
        // Deterministic gate: the trigger blocks on its second getNextRunTime call, i.e. after
        // run 1 completed and while run 2 is being scheduled.
        CountDownLatch run1 = new CountDownLatch(1);
        CountDownLatch run2 = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        FixedRateTrigger trigger = new FixedRateTrigger(100, 5);
        CountDownLatch gate = new CountDownLatch(1);
        trigger.gate = gate;
        trigger.gateOnCall = 2;
        ScheduledFuture<?> future = executor.schedule(() -> {
            if (runs.incrementAndGet() == 1) {
                run1.countDown();
            } else {
                run2.countDown();
            }
        }, trigger);
        ContractSupport.await(run1, "first run");
        // The trigger is now blocked inside its second getNextRunTime call: run 1 is done, run 2
        // is being scheduled. The Future represents the current (scheduled) instance.
        assertFalse(future.isDone(),
                "row A4: the Future must not be done while a next instance is being scheduled");
        gate.countDown();
        ContractSupport.await(run2, "second run");
        future.cancel(false);
        assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row I1/A3: a cancelled repeating task must throw CancellationException from get()");
    }

    @Test
    void listenerEventsRepeatPerRunFollowingTheLifecycleTable() throws Exception {
        // Row A5 — API Javadoc ManagedScheduledExecutorService, Task Lifecycle table sequences
        // 1A–3A then 1B–3B: each run goes through taskSubmitted -> taskStarting -> taskDone,
        // including the taskSubmitted of sequence 1B after "Reschedule".
        RecordingListener listener = new RecordingListener();
        CountDownLatch twoRuns = new CountDownLatch(2);
        ManagedRunnable task = new ManagedRunnable(twoRuns::countDown, listener, Map.of());
        FixedRateTrigger trigger = new FixedRateTrigger(100, 2);
        ScheduledFuture<?> future = executor.schedule(task, trigger);
        Event[] expected = {Event.SUBMITTED, Event.STARTING, Event.DONE,
                Event.SUBMITTED, Event.STARTING, Event.DONE};
        List<Event> observed = new ArrayList<>();
        for (int i = 0; i < expected.length; i++) {
            Invocation invocation = listener.pollOrNull(30_000);
            if (invocation == null) {
                break;
            }
            observed.add(invocation.event());
            assertSame(future, invocation.future(), "row G1: same Future instance across the repetition");
            assertSame(task, invocation.task(), "row G1: same task instance across the repetition");
        }
        assertEquals(java.util.Arrays.asList(expected), observed,
                "row A5: listener events must follow the lifecycle table 1A-3A then 1B-3B");
        ContractSupport.await(twoRuns, "two runs");
        ContractSupport.awaitTrue(future::isDone, "Future to terminate after the trigger stops (row L1)");
        assertNull(listener.pollOrNull(400), "row G5: at-most-once — no extra listener event may arrive");
    }

    @Test
    void triggerReturningNullStopsTheRepetition() throws Exception {
        // Row E3 (reading A, settled by the maintainer): getNextRunTime returning null means no
        // further execution; the repetition stops and the Future terminates (row L1).
        // Row E8: the contract is silent on the terminal value of get() for a repeating task, so
        // only termination is asserted, not the value.
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch twoRuns = new CountDownLatch(2);
        FixedRateTrigger trigger = new FixedRateTrigger(100, 2);
        ScheduledFuture<?> future = executor.schedule(() -> {
            runs.incrementAndGet();
            twoRuns.countDown();
        }, trigger);
        ContractSupport.await(twoRuns, "two runs");
        ContractSupport.awaitTrue(future::isDone, "Future to terminate when the trigger returns null (row L1)");
        ContractSupport.stillness(500); // ~5 periods: no further run may happen
        assertEquals(2, runs.get(), "row E3: a null next run time must stop the repetition");
    }

    @Test
    void cronTriggerDrivesRealisticRepetition() throws Exception {
        // Audit mandate: repetition over time with realistic triggers, CronTrigger included.
        // "* * * * * *" (6 fields) fires every second; generous 30 s latch, no tight bound.
        CountDownLatch twoRuns = new CountDownLatch(2);
        AtomicInteger runs = new AtomicInteger();
        CronTrigger cron = new CronTrigger("* * * * * *", ZoneId.of("UTC"));
        ScheduledFuture<?> future = executor.schedule(() -> {
            runs.incrementAndGet();
            twoRuns.countDown();
        }, cron);
        ContractSupport.await(twoRuns, "two cron-driven runs (one per second)");
        assertTrue(future.cancel(false), "row I3: cancelling an active repeating task must return true");
        int runsAtCancel = runs.get();
        ContractSupport.stillness(3000); // ~3 cron periods: no further run may happen
        assertEquals(runsAtCancel, runs.get(), "row I3/C3: cancellation must stop the repetition");
        assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row A3: a cancelled task must throw CancellationException from get()");
    }
}
