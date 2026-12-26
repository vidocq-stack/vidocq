package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;

/**
 * Contract tests for the JDK-inherited {@code schedule(Runnable/Callable, long, TimeUnit)}
 * (rows C1, C2) and the {@code ScheduledFuture}/{@code Delayed} methods (rows J1, J2 of AUDIT.md).
 * Citations: JDK 25 Javadoc, java.util.concurrent.ScheduledExecutorService / Delayed.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScheduleJdkTest {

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
    void scheduleRunnableWithPositiveDelay() throws Exception {
        // Row C1 — JDK 25 ScheduledExecutorService.schedule(Runnable, long, TimeUnit):
        // "Submits a one-shot task that becomes enabled after the given delay."
        // Return: "a ScheduledFuture representing pending completion of the task and whose get()
        // method will return null upon completion".
        CountDownLatch ran = new CountDownLatch(1);
        ScheduledFuture<?> future = executor.schedule(ran::countDown, 300, TimeUnit.MILLISECONDS);
        // Row J1 — JDK 25 Delayed.getDelay: "Returns the remaining delay associated with this
        // object, in the given time unit."
        long remaining = future.getDelay(TimeUnit.MILLISECONDS);
        assertTrue(remaining > 0 && remaining <= 300,
                "row J1: remaining delay must be positive and at most the requested delay, got " + remaining);
        ContractSupport.await(ran, "delayed task to run");
        assertNull(future.get(30, TimeUnit.SECONDS), "row C1: get() must return null upon completion");
        assertTrue(future.getDelay(TimeUnit.MILLISECONDS) <= 0,
                "row J1: 'zero or negative values indicate that the delay has already elapsed'");
    }

    @Test
    void scheduleCallableWithDelayReturnsValue() throws Exception {
        // Row C2 — JDK 25 schedule(Callable, long, TimeUnit): "Submits a value-returning one-shot
        // task that becomes enabled after the given delay." Return: "a ScheduledFuture that can be
        // used to extract result or cancel".
        ScheduledFuture<String> future = executor.schedule(() -> "value", 50, TimeUnit.MILLISECONDS);
        assertEquals("value", future.get(30, TimeUnit.SECONDS), "row C2: get() must return the call() result");
    }

    @Test
    void zeroDelayIsAllowedAndRuns() throws Exception {
        // Row C1 — JDK 25 ScheduledExecutorService class Javadoc: "Zero and negative delays (but
        // not periods) are also allowed in schedule methods, and are treated as requests for
        // immediate execution."
        CountDownLatch ran = new CountDownLatch(1);
        ScheduledFuture<?> future = executor.schedule(ran::countDown, 0, TimeUnit.MILLISECONDS);
        ContractSupport.await(ran, "zero-delay task to run");
        future.get(30, TimeUnit.SECONDS);
    }

    @Test
    void negativeDelayIsAllowedAndRuns() throws Exception {
        // Row C1 — same citation: negative delays "are treated as requests for immediate execution".
        CountDownLatch ran = new CountDownLatch(1);
        ScheduledFuture<?> future = executor.schedule(ran::countDown, -5, TimeUnit.SECONDS);
        ContractSupport.await(ran, "negative-delay task to run");
        future.get(30, TimeUnit.SECONDS);
    }

    @Test
    void delaySmallerThanTheInternalUnitRuns() throws Exception {
        // Audit mandate (boundary: smaller than the internal unit): 1 nanosecond must be treated
        // as an immediate-execution request, not lost or rejected.
        CountDownLatch ran = new CountDownLatch(1);
        ScheduledFuture<?> future = executor.schedule(ran::countDown, 1, TimeUnit.NANOSECONDS);
        ContractSupport.await(ran, "nanosecond-delay task to run");
        future.get(30, TimeUnit.SECONDS);
    }

    @Test
    void veryLargeDelayCanBeCancelled() throws Exception {
        // Audit mandate (boundary: very large): a far-future task stays pending, can be cancelled,
        // and then never runs (row I3: "if this task has not started when cancel is called, this
        // task should never run").
        CountDownLatch ran = new CountDownLatch(1);
        ScheduledFuture<?> future = executor.schedule(ran::countDown, 365, TimeUnit.DAYS);
        assertTrue(future.getDelay(TimeUnit.DAYS) > 300,
                "row J1: remaining delay of a far-future task must be large");
        assertTrue(future.cancel(false), "row I3: cancelling a pending task must return true");
        ContractSupport.stillness(300);
        assertEquals(1, ran.getCount(), "row I3: a cancelled-before-start task must never run");
        assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row A3/I1: a cancelled task must throw CancellationException from get()");
    }

    @Test
    void nullArgumentsThrowNPE() {
        // Row C1 — "NullPointerException - if command or unit is null".
        // Row C2 — "NullPointerException - if callable or unit is null".
        assertThrows(NullPointerException.class,
                () -> executor.schedule((Runnable) null, 1, TimeUnit.SECONDS), "row C1: null command");
        assertThrows(NullPointerException.class,
                () -> executor.schedule(() -> {
                }, 1, null), "row C1: null unit");
        assertThrows(NullPointerException.class,
                () -> executor.schedule((java.util.concurrent.Callable<Object>) null, 1, TimeUnit.SECONDS),
                "row C2: null callable");
        assertThrows(NullPointerException.class,
                () -> executor.schedule(() -> "v", 1, null), "row C2: null unit");
    }

    @Test
    void compareToIsConsistentWithGetDelay() {
        // Row J2 — JDK 25 Delayed: "An implementation of this interface must define a compareTo
        // method that provides an ordering consistent with its getDelay method."
        ScheduledFuture<?> far = executor.schedule(() -> {
        }, 10, TimeUnit.SECONDS);
        ScheduledFuture<?> near = executor.schedule(() -> {
        }, 1, TimeUnit.SECONDS);
        try {
            assertTrue(far.getDelay(TimeUnit.MILLISECONDS) > near.getDelay(TimeUnit.MILLISECONDS),
                    "fixture: far task must have the larger remaining delay");
            assertTrue(far.compareTo(near) > 0,
                    "row J2: larger remaining delay must compare greater");
            assertTrue(near.compareTo(far) < 0,
                    "row J2: smaller remaining delay must compare less");
        } finally {
            far.cancel(false);
            near.cancel(false);
        }
    }
}
