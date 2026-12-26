package io.vidocq.huygens.core.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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
 * Contract tests for the two audit invariants on a mixed workload (rows L1, L2, D14 of AUDIT.md):
 * every Future eventually terminates, and nothing survives the container shutdown.
 * Citations: Jakarta Concurrency Specification 3.1 §3.2 "Lifecycle" (four shutdown steps);
 * JDK 25 java.util.concurrent.Future / ExecutorService.
 */
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ShutdownInvariantTest {

    private ManagedScheduledExecutorService executor;

    @BeforeEach
    void setUp() {
        executor = ContractSupport.newExecutor();
    }

    @AfterEach
    void tearDown() {
        if (executor != null) {
            try {
                ContractSupport.shutdown(executor);
            } catch (RuntimeException alreadyShutdown) {
                // Contract silent on repeated container-side shutdown.
            }
        }
    }

    @Test
    void everyFutureTerminatesAndNothingSurvivesContainerShutdown() throws Exception {
        // Rows L1/L2/D14 — mixed workload: pending one-shot tasks, a running task, a repeating
        // task. Spec 3.1 §3.2 shutdown steps: (1) new submissions rejected, (2) submitted tasks
        // cancelled if not running, (3) running threads interrupted, (4) listeners invoked.
        RecordingListener listener = new RecordingListener();
        List<Future<?>> futures = new ArrayList<>();
        AtomicInteger pendingRuns = new AtomicInteger();
        AtomicInteger periodicRuns = new AtomicInteger();
        CountDownLatch periodicStarted = new CountDownLatch(2);
        CountDownLatch runningStarted = new CountDownLatch(1);
        CountDownLatch runningInterrupted = new CountDownLatch(1);
        AtomicBoolean sawInterrupt = new AtomicBoolean();

        // Two pending one-shot tasks (far future).
        for (int i = 0; i < 2; i++) {
            ManagedRunnable pending = new ManagedRunnable(pendingRuns::incrementAndGet, listener, Map.of());
            futures.add(executor.schedule(pending, 1, TimeUnit.HOURS));
        }
        // One running task, blocked interruptibly.
        ManagedRunnable running = new ManagedRunnable(() -> {
            runningStarted.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                sawInterrupt.set(true);
                runningInterrupted.countDown();
            }
        }, listener, Map.of());
        futures.add(executor.submit(running));
        // One repeating task.
        ManagedRunnable periodic = new ManagedRunnable(() -> {
            periodicRuns.incrementAndGet();
            periodicStarted.countDown();
        }, listener, Map.of());
        futures.add(executor.scheduleAtFixedRate(periodic, 0, 100, TimeUnit.MILLISECONDS));

        ContractSupport.await(runningStarted, "running task to start");
        ContractSupport.await(periodicStarted, "periodic task to run twice");

        ContractSupport.shutdown(executor);

        // Step 1: new submissions are rejected.
        assertThrows(RejectedExecutionException.class, () -> executor.submit(() -> "x"),
                "row D14.1: submissions after shutdown must be rejected");

        // Steps 2–4 + row L1: every Future terminates; listeners are invoked for each task.
        // Each of the 4 tasks must see a terminal listener pair (taskAborted and/or taskDone).
        int terminalEvents = 0;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (terminalEvents < 4 && System.nanoTime() < deadline) {
            Invocation invocation = listener.pollOrNull(500);
            if (invocation != null && (invocation.event() == Event.DONE || invocation.event() == Event.ABORTED)) {
                terminalEvents++;
            }
        }
        assertTrue(terminalEvents >= 4,
                "row D14.4: every registered listener must be invoked at shutdown (saw " + terminalEvents + ")");
        for (Future<?> future : futures) {
            ContractSupport.awaitTrue(future::isDone, "row L1: every Future must terminate at shutdown");
        }
        // Step 3: the running thread was interrupted.
        ContractSupport.await(runningInterrupted, "running thread to be interrupted (row D14.3)");
        assertTrue(sawInterrupt.get(), "row D14.3: running thread interrupted");
        // Step 2: pending tasks never ran and were cancelled.
        assertEquals(0, pendingRuns.get(), "row D14.2: pending tasks must be cancelled, not run");
        for (int i = 0; i < 2; i++) {
            int index = i;
            assertThrows(CancellationException.class, () -> futures.get(index).get(30, TimeUnit.SECONDS),
                    "row D14.2/A3: pending task cancelled at shutdown");
        }
        // Row L2: the repeating task stops; no execution occurs after shutdown.
        int periodicAtShutdown = periodicRuns.get();
        ContractSupport.stillness(500); // ~5 periods
        assertEquals(periodicAtShutdown, periodicRuns.get(), "row L2: nothing may run after shutdown");
    }
}
