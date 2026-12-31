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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.microprofile.faulttolerance.exceptions.CircuitBreakerOpenException;
import org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** MP FT 4.1 §5: CLOSED → OPEN → HALF_OPEN → CLOSED/OPEN transitions and the failOn/skipOn rules. */
class CircuitBreakerEngineTransitionsTest {

    private static final String BEAN = "io.example.Breaker";
    private static final String METHOD = "call";
    private static final String OK = "ok";

    private final CircuitBreakerEngineTest.TestRegistry registry = new CircuitBreakerEngineTest.TestRegistry();

    private CircuitBreakerState state() {
        return registry.circuit(BEAN, METHOD).state();
    }

    private static CircuitBreakerConfig config(int volume, double ratio, int successThreshold,
                                               Class<?>[] failOn, Class<?>[] skipOn) {
        @SuppressWarnings("unchecked")
        Class<? extends Throwable>[] fail = (Class<? extends Throwable>[]) failOn;
        @SuppressWarnings("unchecked")
        Class<? extends Throwable>[] skip = (Class<? extends Throwable>[]) skipOn;
        return new CircuitBreakerConfig(volume, ratio, 100, ChronoUnit.MILLIS, successThreshold, fail, skip);
    }

    private static Object fail(RuntimeException failure) {
        throw failure;
    }

    private CircuitBreakerEngine openedEngine(int successThreshold, Class<?>[] skipOn) {
        CircuitBreakerEngine engine = new CircuitBreakerEngine(
                config(1, 1.0, successThreshold, new Class[]{RuntimeException.class}, skipOn), registry);
        assertThrows(IllegalStateException.class,
                () -> engine.execute(() -> fail(new IllegalStateException("boom")), BEAN, METHOD));
        assertEquals(CircuitBreakerState.OPEN, state());
        return engine;
    }

    @Test
    void openCircuitFailsFastUntilTheDelayElapses() {
        CircuitBreakerEngine engine = openedEngine(1, new Class[0]);
        registry.advanceMillis(40);

        CircuitBreakerOpenException thrown = assertThrows(CircuitBreakerOpenException.class,
                () -> engine.execute(() -> OK, BEAN, METHOD));

        assertTrue(thrown.getMessage().contains("60 ms"), thrown::getMessage);
    }

    @Test
    void halfOpenClosesAfterTheSuccessThreshold() throws Exception {
        CircuitBreakerEngine engine = openedEngine(2, new Class[0]);
        registry.advanceMillis(100);

        assertEquals(OK, engine.execute(() -> OK, BEAN, METHOD));
        assertEquals(CircuitBreakerState.HALF_OPEN, state());

        assertEquals(OK, engine.execute(() -> OK, BEAN, METHOD));
        assertEquals(CircuitBreakerState.CLOSED, state());
    }

    @Test
    void failureInHalfOpenReopensTheCircuit() throws Exception {
        CircuitBreakerEngine engine = openedEngine(2, new Class[0]);
        registry.advanceMillis(150);
        assertEquals(OK, engine.execute(() -> OK, BEAN, METHOD));

        assertThrows(IllegalStateException.class,
                () -> engine.execute(() -> fail(new IllegalStateException("again")), BEAN, METHOD));

        assertEquals(CircuitBreakerState.OPEN, state());
    }

    /**
     * MP FT 4.1, "Configuring which exceptions are considered a failure": "if the thrown object is assignable to any
     * value in the skipOn parameter, it is considered a success". It ends its trial call as one.
     */
    @Test
    void aSkippedExceptionIsASuccessfulTrialCall() throws Exception {
        CircuitBreakerEngine engine = openedEngine(2, new Class[]{UnsupportedOperationException.class});
        registry.advanceMillis(100);
        assertEquals(OK, engine.execute(() -> OK, BEAN, METHOD));
        assertEquals(CircuitBreakerState.HALF_OPEN, state());

        assertThrows(UnsupportedOperationException.class,
                () -> engine.execute(() -> fail(new UnsupportedOperationException("skip")), BEAN, METHOD));

        assertEquals(CircuitBreakerState.CLOSED, state());
    }

    @Test
    void skipOnFailuresCountAsSuccessesInClosed() {
        CircuitBreakerEngine engine = new CircuitBreakerEngine(
                config(2, 0.5, 1, new Class[]{RuntimeException.class}, new Class[]{IllegalArgumentException.class}),
                registry);

        for (int i = 0; i < 4; i++) {
            assertThrows(IllegalArgumentException.class,
                    () -> engine.execute(() -> fail(new IllegalArgumentException("skipped")), BEAN, METHOD));
        }

        assertEquals(CircuitBreakerState.CLOSED, state());
    }

    @Test
    void failuresOutsideFailOnDoNotOpenTheCircuit() {
        CircuitBreakerEngine engine = new CircuitBreakerEngine(
                config(1, 0.5, 1, new Class[]{IOException.class}, new Class[0]), registry);

        assertThrows(IllegalStateException.class,
                () -> engine.execute(() -> fail(new IllegalStateException("other")), BEAN, METHOD));

        assertEquals(CircuitBreakerState.CLOSED, state());
    }

    /** MP FT 4.1, {@code CircuitBreaker.delay}: "0 means no delay" (BUG-20261205-51). */
    @Test
    void zeroDelayTriesTheMethodAgainAtTheNextCall() throws Exception {
        @SuppressWarnings("unchecked")
        Class<? extends Throwable>[] failOn = new Class[]{RuntimeException.class};
        CircuitBreakerEngine engine = new CircuitBreakerEngine(
                new CircuitBreakerConfig(1, 1.0, 0, ChronoUnit.MILLIS, 1, failOn, null), registry);
        assertThrows(IllegalStateException.class,
                () -> engine.execute(() -> fail(new IllegalStateException("boom")), BEAN, METHOD));
        assertEquals(CircuitBreakerState.OPEN, state());

        assertEquals(OK, engine.execute(() -> OK, BEAN, METHOD));

        assertEquals(CircuitBreakerState.CLOSED, state());
    }

    /**
     * MP FT 4.1, {@code CircuitBreaker.failureRatio}: "The value must be between 0 and 1 inclusive", and the circuit
     * "will trip if the number of failures exceed the failureRatio within the rolling window": with 0, one failure
     * opens it, and successes alone never do (BUG-20261205-51).
     */
    @Test
    void zeroFailureRatioOpensAtTheFirstFailureOnly() throws Exception {
        CircuitBreakerEngine engine = new CircuitBreakerEngine(
                config(2, 0.0, 1, new Class[]{RuntimeException.class}, new Class[0]), registry);
        for (int i = 0; i < 4; i++) {
            assertEquals(OK, engine.execute(() -> OK, BEAN, METHOD));
        }
        assertEquals(CircuitBreakerState.CLOSED, state());

        assertThrows(IllegalStateException.class,
                () -> engine.execute(() -> fail(new IllegalStateException("boom")), BEAN, METHOD));

        assertEquals(CircuitBreakerState.OPEN, state());
    }

    /** A call that has entered the method and waits there until the test says how it ends. */
    private static final class Call {
        private final CompletableFuture<Object> end = new CompletableFuture<>();
        private final CompletableFuture<Object> result = new CompletableFuture<>();
        private final Thread thread;

        Call(CircuitBreakerEngine engine, Circuit.Listener listener) throws InterruptedException {
            CountDownLatch entered = new CountDownLatch(1);
            thread = Thread.ofVirtual().start(() -> {
                try {
                    result.complete(engine.execute(() -> {
                        entered.countDown();
                        return end.get();
                    }, BEAN, METHOD, listener));
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
            assertTrue(entered.await(30, TimeUnit.SECONDS), "the call was refused");
        }

        Call(CircuitBreakerEngine engine) throws InterruptedException {
            this(engine, Circuit.Listener.NONE);
        }

        void succeeds() throws InterruptedException {
            end.complete(OK);
            thread.join();
            assertEquals(OK, result.join());
        }

        void fails() throws InterruptedException {
            end.completeExceptionally(new IllegalStateException("down"));
            thread.join();
            assertTrue(result.isCompletedExceptionally());
        }

        void isInterrupted() throws InterruptedException {
            thread.interrupt();
            thread.join();
            assertTrue(result.isCompletedExceptionally());
        }
    }

    private static CircuitBreakerEngine engine(CircuitBreakerStateRegistry registry, int volume, int successThreshold) {
        return new CircuitBreakerEngine(
                config(volume, 1.0, successThreshold, new Class[]{Exception.class}, new Class[0]), registry);
    }

    private void assertRefused(CircuitBreakerEngine engine) {
        assertThrows(CircuitBreakerOpenException.class, () -> engine.execute(() -> OK, BEAN, METHOD));
    }

    /**
     * MP FT 4.1, Circuit Breaker: "In half-open state, a configurable number of trial executions of the service are
     * allowed"; {@code successThreshold} "controls the number of trial calls which are allowed when the circuit
     * breaker is half-open" (BUG-20261205-52).
     */
    @Test
    void aHalfOpenCircuitRefusesTheCallsBeyondTheTrialCalls() throws Exception {
        CircuitBreakerEngine engine = openedEngine(2, new Class[0]);
        registry.advanceMillis(100);
        Call first = new Call(engine);
        Call second = new Call(engine);

        CircuitBreakerOpenException refused = assertThrows(CircuitBreakerOpenException.class,
                () -> engine.execute(() -> OK, BEAN, METHOD));
        assertTrue(refused.getMessage().contains("HALF_OPEN"), refused::getMessage);

        first.succeeds();
        assertRefused(engine); // a trial call that succeeded is one of the two, and the other is running
        assertEquals(CircuitBreakerState.HALF_OPEN, state());

        second.succeeds();
        assertEquals(CircuitBreakerState.CLOSED, state());
        assertEquals(OK, engine.execute(() -> OK, BEAN, METHOD));
    }

    /** However many calls arrive at once when the delay ends, one of them is the trial call. */
    @Test
    void concurrentCallsAtTheEndOfTheDelayLeaveOneTrialCall() throws Exception {
        CircuitBreakerEngine engine = openedEngine(1, new Class[0]);
        registry.advanceMillis(100);
        int callers = 200;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch refused = new CountDownLatch(callers - 1);
        AtomicInteger entered = new AtomicInteger();
        CompletableFuture<Object> end = new CompletableFuture<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    engine.execute(() -> {
                        entered.incrementAndGet();
                        return end.get();
                    }, BEAN, METHOD);
                } catch (Exception _) {
                    refused.countDown();
                }
            }));
        }

        start.countDown();
        boolean allRefused = refused.await(30, TimeUnit.SECONDS);
        end.complete(OK);
        for (Thread thread : threads) {
            thread.join();
        }

        assertTrue(allRefused, "more than one call entered the method");
        assertEquals(1, entered.get());
        assertEquals(CircuitBreakerState.CLOSED, state());
    }

    /** A trial call that fails or is interrupted ends the round: the next one has all its trial calls. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTrialCallThatEndsWithAnExceptionKeepsNoPermit(boolean interrupted) throws Exception {
        CircuitBreakerEngine engine = engine(registry, 1, 1);
        new Call(engine).fails();
        registry.advanceMillis(100);

        Call trial = new Call(engine);
        if (interrupted) {
            trial.isInterrupted();
        } else {
            trial.fails();
        }
        assertEquals(CircuitBreakerState.OPEN, state());
        assertRefused(engine);

        registry.advanceMillis(100);
        new Call(engine).succeeds();
        assertEquals(CircuitBreakerState.CLOSED, state());
    }

    /** {@code @Timeout} runs inside the circuit breaker: a trial call whose stage never completes ends there. */
    @Test
    void aTimeoutEndsATrialCallThatNeverCompletes() throws Exception {
        CircuitBreakerEngine engine = engine(registry, 1, 1);
        new Call(engine).fails();
        registry.advanceMillis(100);
        CompletableFuture<Object> never = new CompletableFuture<>();
        TimeoutConfig shortTimeout = new TimeoutConfig(1, ChronoUnit.MILLIS);

        assertThrows(TimeoutException.class, () -> engine.execute(
                () -> TimeoutEngine.execute(never::get, shortTimeout, true), BEAN, METHOD));

        assertEquals(CircuitBreakerState.OPEN, state());
        registry.advanceMillis(100);
        new Call(engine).succeeds();
        assertEquals(CircuitBreakerState.CLOSED, state());
    }

    /**
     * "Circuit breaker state transitions will reset the Circuit Breaker's records": the outcome of a call admitted
     * before a transition counts neither as a trial call nor as a failure of the state that follows.
     */
    @Test
    void aCallThatEndsAfterATransitionCountsForNothing() throws Exception {
        CircuitBreakerEngine engine = engine(registry, 1, 2);
        Call admittedClosed = new Call(engine);
        Call alsoAdmittedClosed = new Call(engine);
        new Call(engine).fails();
        registry.advanceMillis(60);
        admittedClosed.fails(); // the circuit has been open for 60 ms, and still is
        registry.advanceMillis(40);

        Call trial = new Call(engine);
        alsoAdmittedClosed.fails();
        assertEquals(CircuitBreakerState.HALF_OPEN, state());
        Call staleTrial = new Call(engine);
        trial.fails();
        registry.advanceMillis(100);

        Call first = new Call(engine);
        staleTrial.succeeds(); // of the previous half-open round
        first.succeeds();
        assertEquals(CircuitBreakerState.HALF_OPEN, state());
        new Call(engine).succeeds();
        assertEquals(CircuitBreakerState.CLOSED, state());
    }

    /** Each transition is told once, whichever call makes it and however many are running. */
    @Test
    void eachTransitionIsToldOnce() throws Exception {
        CircuitBreakerEngine engine = engine(registry, 1, 1);
        List<String> transitions = Collections.synchronizedList(new ArrayList<>());
        Circuit.Listener listener = (from, to) -> transitions.add(from + ">" + to);
        Call late = new Call(engine, listener);

        new Call(engine, listener).fails();
        late.fails();
        registry.advanceMillis(100);
        Call trial = new Call(engine, listener);
        assertThrows(CircuitBreakerOpenException.class, () -> engine.execute(() -> OK, BEAN, METHOD, listener));
        trial.fails();
        registry.advanceMillis(100);
        new Call(engine, listener).succeeds();

        assertEquals(List.of("CLOSED>OPEN", "OPEN>HALF_OPEN", "HALF_OPEN>OPEN", "OPEN>HALF_OPEN", "HALF_OPEN>CLOSED"),
                transitions);
    }

    @Test
    void slidingWindowForgetsTheOldestOutcomes() throws Exception {
        CircuitBreakerEngine engine = new CircuitBreakerEngine(
                config(2, 1.0, 1, new Class[]{RuntimeException.class}, new Class[0]), registry);
        RuntimeException failure = new IllegalStateException("f");

        assertThrows(IllegalStateException.class, () -> engine.execute(() -> fail(failure), BEAN, METHOD));
        engine.execute(() -> OK, BEAN, METHOD);
        engine.execute(() -> OK, BEAN, METHOD);
        assertThrows(IllegalStateException.class, () -> engine.execute(() -> fail(failure), BEAN, METHOD));
        assertEquals(CircuitBreakerState.CLOSED, state());

        assertThrows(IllegalStateException.class, () -> engine.execute(() -> fail(failure), BEAN, METHOD));

        assertEquals(CircuitBreakerState.OPEN, state());
    }
}
