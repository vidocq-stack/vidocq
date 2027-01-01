/*
 * Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License, v. 2.0 are satisfied: GNU General Public License, version 2
 * or any later version, which is available at
 * https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
 *
 * It is also made available under the European Union Public Licence v. 1.2,
 * which is available at
 * https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12
 *
 * SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
 */
package io.vidocq.microprofile.heisenberg.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.eclipse.microprofile.faulttolerance.Asynchronous;
import org.eclipse.microprofile.faulttolerance.Fallback;
import org.eclipse.microprofile.faulttolerance.Timeout;
import org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * An asynchronous {@code @Timeout} call ends at its deadline although guarded methods that ignore interrupts and burn
 * CPU hold every carrier of the virtual-thread scheduler (BUG-20270101-53). The methods go on spinning, as the
 * specification allows; what is checked is that the caller's future completes while they still do.
 *
 * <p>Needs a JVM of its own, with {@value #CARRIERS} carriers: see the {@code starved-carriers} surefire execution.</p>
 */
@Tag("starved-carriers")
class TimeoutStarvedCarriersTest {

    private static final int CARRIERS = 2;
    /** Longer than every wait below: a spinner only ends when the test releases it, or when the test is broken. */
    private static final long SPIN_NANOS = TimeUnit.SECONDS.toNanos(20);
    private static final long GUARD_SECONDS = 8;

    static class Spinning {
        final AtomicBoolean release = new AtomicBoolean();
        /** Calls made; each one runs its method once, possibly long after the call has ended. */
        final AtomicInteger issued = new AtomicInteger();
        /** Methods that have returned. */
        final AtomicInteger returned = new AtomicInteger();
        /** Methods that returned because they saw what they were waiting for, before anyone released them. */
        final AtomicInteger ended = new AtomicInteger();

        private String spin() {
            long until = System.nanoTime() + SPIN_NANOS;
            while (!release.get() && System.nanoTime() < until) {
                Thread.onSpinWait();
            }
            ended.incrementAndGet();
            returned.incrementAndGet();
            return "method";
        }

        @Asynchronous
        @Timeout(500)
        @Fallback(fallbackMethod = "stageFallback")
        public CompletionStage<String> stage() {
            return CompletableFuture.completedFuture(spin());
        }

        public CompletionStage<String> stageFallback() {
            return CompletableFuture.completedFuture("fallback");
        }

        @Asynchronous
        @Timeout(500)
        public Future<String> future() {
            return CompletableFuture.completedFuture(spin());
        }

        /** Synchronous, and ends by itself well after its deadline, whatever interrupts it. */
        @Timeout(200)
        public String late() {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (System.nanoTime() < until) {
                Thread.onSpinWait();
            }
            returned.incrementAndGet();
            return "method";
        }

        /** Synchronous, burns CPU until it is interrupted. */
        @Timeout(500)
        public String untilInterrupted() {
            long until = System.nanoTime() + SPIN_NANOS;
            while (!Thread.currentThread().isInterrupted() && !release.get() && System.nanoTime() < until) {
                Thread.onSpinWait();
            }
            if (Thread.currentThread().isInterrupted()) {
                ended.incrementAndGet();
            }
            returned.incrementAndGet();
            return "method";
        }
    }

    private final Spinning bean = new Spinning();

    @BeforeEach
    void theSchedulerHasTwoCarriers() {
        assertEquals(String.valueOf(CARRIERS), System.getProperty("jdk.virtualThreadScheduler.parallelism"),
                "run through the starved-carriers surefire execution");
    }

    @AfterEach
    void releaseTheSpinners() throws Exception {
        bean.release.set(true);
        await(() -> bean.returned.get() == bean.issued.get());
        assertEquals(bean.issued.get(), bean.returned.get(), "every method has returned");
    }

    /** Waits, this platform thread only, for {@code reached}, or for the guard delay. */
    private static void await(BooleanSupplier reached) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(GUARD_SECONDS);
        while (!reached.getAsBoolean() && System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    private Object call(String name) throws Exception {
        bean.issued.incrementAndGet();
        Method method = Spinning.class.getMethod(name);
        return PolicyComposer.invoke(() -> method.invoke(bean), bean, method, new Object[0]);
    }

    private List<CompletableFuture<?>> calls(String name, int count) throws Exception {
        List<CompletableFuture<?>> calls = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            calls.add((CompletableFuture<?>) call(name));
        }
        return calls;
    }

    @Test
    void theFallbackCompletesTheStageWhileTheMethodsHoldEveryCarrier() throws Exception {
        for (CompletableFuture<?> stage : calls("stage", CARRIERS)) {
            assertEquals("fallback", stage.get(GUARD_SECONDS, TimeUnit.SECONDS));
        }
        assertEquals(0, bean.ended.get(), "the fallback waited for a guarded method to end");
    }

    @Test
    void theFutureFailsWithTimeoutExceptionWhileTheMethodsHoldEveryCarrier() throws Exception {
        for (CompletableFuture<?> future : calls("future", CARRIERS)) {
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> future.get(GUARD_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, failure.getCause());
        }
        assertEquals(0, bean.ended.get(), "the timeout waited for a guarded method to end");
    }

    @Test
    void oneRoundOfOverrunsLeavesNothingBehindForTheNext() throws Exception {
        for (int round = 0; round < 3; round++) {
            for (CompletableFuture<?> stage : calls("stage", CARRIERS)) {
                assertEquals("fallback", stage.get(GUARD_SECONDS, TimeUnit.SECONDS));
            }
            assertEquals(CARRIERS * round, bean.ended.get(), "the fallback waited for a guarded method to end");
            releaseTheSpinners();
            bean.release.set(false);
        }
    }

    /** Runs {@code name} on {@value #CARRIERS} virtual threads at once and hands back what each call ends with. */
    private List<CompletableFuture<Object>> callsFromVirtualThreads(String name) {
        List<CompletableFuture<Object>> outcomes = new ArrayList<>();
        for (int i = 0; i < CARRIERS; i++) {
            CompletableFuture<Object> outcome = new CompletableFuture<>();
            outcomes.add(outcome);
            Thread.ofVirtual().start(() -> {
                try {
                    outcome.complete(call(name));
                } catch (Exception e) {
                    outcome.completeExceptionally(e);
                }
            });
        }
        return outcomes;
    }

    @Test
    void aSynchronousMethodThatEndsLateTimesOutThoughNothingCouldInterruptIt() {
        for (CompletableFuture<Object> outcome : callsFromVirtualThreads("late")) {
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> outcome.get(GUARD_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, failure.getCause());
        }
    }

    @Test
    void aSynchronousMethodIsInterruptedWhileTheCallersHoldEveryCarrier() {
        for (CompletableFuture<Object> outcome : callsFromVirtualThreads("untilInterrupted")) {
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> outcome.get(GUARD_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, failure.getCause());
        }
        assertEquals(CARRIERS, bean.ended.get(), "each method was interrupted, long before it would have given up");
    }

    @Test
    void callsQueuedBehindTheSpinningOnesEndToo() throws Exception {
        for (CompletableFuture<?> stage : calls("stage", 3 * CARRIERS)) {
            assertEquals("fallback", stage.get(GUARD_SECONDS, TimeUnit.SECONDS));
        }
        assertEquals(0, bean.ended.get(), "a queued call waited for a guarded method to end");
    }
}
