package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;

/**
 * Contract tests for {@code scheduleAtFixedRate} and {@code scheduleWithFixedDelay}
 * (rows C3, C4 of AUDIT.md). Citations: JDK 25 Javadoc,
 * java.util.concurrent.ScheduledExecutorService.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PeriodicJdkTest {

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
    void fixedRateRepeatsIndefinitelyUntilCancelled() throws Exception {
        // Row C3 — JDK 25 scheduleAtFixedRate: "Submits a periodic action that becomes enabled
        // first after the given initial delay, and subsequently with the given period; that is,
        // executions will commence after initialDelay, then initialDelay + period, then
        // initialDelay + 2 * period, and so on."
        // "The sequence of task executions continues indefinitely until ... The task is explicitly
        // cancelled via the returned future."
        CountDownLatch threeRuns = new CountDownLatch(3);
        ScheduledFuture<?> future = executor.scheduleAtFixedRate(threeRuns::countDown, 0, 100,
                TimeUnit.MILLISECONDS);
        ContractSupport.await(threeRuns, "three fixed-rate runs");
        assertFalse(future.isDone(), "row C3: a repeating task must not be done while active");
        assertTrue(future.cancel(false), "row I3: cancelling an active periodic task must return true");
        assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row C3: get() must throw upon task cancellation");
    }

    @Test
    void fixedRateRejectsNonPositivePeriod() {
        // Row C3 — "IllegalArgumentException - if period less than or equal to zero".
        assertThrows(IllegalArgumentException.class,
                () -> executor.scheduleAtFixedRate(() -> {
                }, 0, 0, TimeUnit.MILLISECONDS), "row C3: zero period");
        assertThrows(IllegalArgumentException.class,
                () -> executor.scheduleAtFixedRate(() -> {
                }, 0, -1, TimeUnit.MILLISECONDS), "row C3: negative period");
    }

    @Test
    void fixedDelayRejectsNonPositiveDelay() {
        // Row C4 — "IllegalArgumentException - if delay less than or equal to zero".
        assertThrows(IllegalArgumentException.class,
                () -> executor.scheduleWithFixedDelay(() -> {
                }, 0, 0, TimeUnit.MILLISECONDS), "row C4: zero delay");
        assertThrows(IllegalArgumentException.class,
                () -> executor.scheduleWithFixedDelay(() -> {
                }, 0, -1, TimeUnit.MILLISECONDS), "row C4: negative delay");
    }

    @Test
    void periodicMethodsRejectNullArguments() {
        // Rows C3/C4 — "NullPointerException - if command or unit is null".
        assertThrows(NullPointerException.class,
                () -> executor.scheduleAtFixedRate(null, 0, 100, TimeUnit.MILLISECONDS), "row C3: null command");
        assertThrows(NullPointerException.class,
                () -> executor.scheduleAtFixedRate(() -> {
                }, 0, 100, null), "row C3: null unit");
        assertThrows(NullPointerException.class,
                () -> executor.scheduleWithFixedDelay(null, 0, 100, TimeUnit.MILLISECONDS), "row C4: null command");
        assertThrows(NullPointerException.class,
                () -> executor.scheduleWithFixedDelay(() -> {
                }, 0, 100, null), "row C4: null unit");
    }

    @Test
    void fixedRateNeverRunsConcurrentExecutions() throws Exception {
        // Row C3 — "If any execution of this task takes longer than its period, then subsequent
        // executions may start late, but will not concurrently execute."
        AtomicBoolean inside = new AtomicBoolean();
        AtomicBoolean concurrent = new AtomicBoolean();
        CountDownLatch threeRuns = new CountDownLatch(3);
        ScheduledFuture<?> future = executor.scheduleAtFixedRate(() -> {
            if (!inside.compareAndSet(false, true)) {
                concurrent.set(true);
            }
            try {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(250)); // slow callback: 2.5x the period
            } finally {
                inside.set(false);
            }
            threeRuns.countDown();
        }, 0, 100, TimeUnit.MILLISECONDS);
        ContractSupport.await(threeRuns, "three slow fixed-rate runs");
        assertFalse(concurrent.get(), "row C3: executions must never run concurrently");
        future.cancel(false);
    }

    @Test
    void exceptionInOneExecutionSuppressesSubsequentExecutions() throws Exception {
        // Row C3 — "An execution of the task throws an exception. In this case calling get on the
        // returned future will throw ExecutionException, holding the exception as its cause.
        // Subsequent executions are suppressed. Subsequent calls to isDone() on the returned future
        // will return true."
        IllegalStateException boom = new IllegalStateException("periodic boom");
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch twoRuns = new CountDownLatch(2);
        ScheduledFuture<?> future = executor.scheduleAtFixedRate(() -> {
            if (runs.incrementAndGet() == 2) {
                twoRuns.countDown();
                throw boom;
            }
            twoRuns.countDown();
        }, 0, 100, TimeUnit.MILLISECONDS);
        ContractSupport.await(twoRuns, "two runs (second one fails)");
        ContractSupport.awaitTrue(future::isDone, "Future to be done after the failing execution");
        ExecutionException ee = assertThrows(ExecutionException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row C3: get() must throw ExecutionException after a failing execution");
        assertSame(boom, ee.getCause(), "row C3: ExecutionException must hold the task exception as cause");
        assertTrue(future.isDone(), "row C3: isDone() must return true after suppression");
        ContractSupport.stillness(500); // ~5 periods
        assertEquals(2, runs.get(), "row C3: subsequent executions must be suppressed");
    }

    @Test
    void fixedRateFutureGetNeverReturnsNormallyWhileRepeating() throws Exception {
        // Row C3 — "The future's get() method will never return normally, and will throw an
        // exception upon task cancellation or abnormal termination of a task execution."
        CountDownLatch runs = new CountDownLatch(2);
        ScheduledFuture<?> future = executor.scheduleAtFixedRate(runs::countDown, 0, 100,
                TimeUnit.MILLISECONDS);
        ContractSupport.await(runs, "two runs");
        assertThrows(TimeoutException.class, () -> future.get(300, TimeUnit.MILLISECONDS),
                "row C3: get() must not return normally while the task keeps repeating");
        future.cancel(false);
        assertThrows(CancellationException.class, () -> future.get(30, TimeUnit.SECONDS),
                "row C3: get() must throw upon cancellation");
    }

    @Test
    void fixedDelayWaitsBetweenTerminationAndNextCommencement() throws Exception {
        // Row C4 — JDK 25 scheduleWithFixedDelay: "subsequently with the given delay between the
        // termination of one execution and the commencement of the next."
        CountDownLatch threeRuns = new CountDownLatch(3);
        long[] starts = new long[3];
        AtomicInteger index = new AtomicInteger();
        ScheduledFuture<?> future = executor.scheduleWithFixedDelay(() -> {
            int i = index.getAndIncrement();
            if (i < 3) {
                starts[i] = System.nanoTime();
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50)); // task duration
            threeRuns.countDown();
        }, 0, 150, TimeUnit.MILLISECONDS);
        ContractSupport.await(threeRuns, "three fixed-delay runs");
        future.cancel(false);
        // Loose lower bound (half the delay): start-to-start must be at least delay + duration;
        // asserting >= delay/2 only catches gross violations, per the no-tight-bounds rule.
        for (int i = 1; i < 3; i++) {
            long gapMillis = (starts[i] - starts[i - 1]) / 1_000_000;
            assertTrue(gapMillis >= 75,
                    "row C4: consecutive starts must be separated by about delay + duration, gap was "
                            + gapMillis + " ms");
        }
    }
}
