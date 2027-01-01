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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TimeoutEngineTest {

    @Test
    void executionCompletesBeforeDeadlineReturnsResult() throws Exception {
        // §4: if the invocation finishes before the deadline, the result is returned normally.
        TimeoutConfig config = new TimeoutConfig(500, ChronoUnit.MILLIS);

        Object result = TimeoutEngine.execute(() -> "success", config);

        assertEquals("success", result);
    }

    @Test
    void executionExceedsDeadlineThrowsTimeoutException() {
        // §4: if the invocation exceeds the timeout value, the MP FT TimeoutException is thrown.
        TimeoutConfig config = new TimeoutConfig(100, ChronoUnit.MILLIS);

        assertThrows(TimeoutException.class, () ->
                TimeoutEngine.execute(() -> {
                    // Waits for the interruption the timeout sends: nothing releases the latch.
                    new CountDownLatch(1).await(30, TimeUnit.SECONDS);
                    return "too-late";
                }, config)
        );
    }

    @Test
    void exceptionFromInvocationIsPropagatedBeforeDeadline() {
        // §4: exceptions thrown before the deadline are propagated as-is.
        TimeoutConfig config = new TimeoutConfig(500, ChronoUnit.MILLIS);

        IOException ex = assertThrows(IOException.class, () ->
                TimeoutEngine.execute(() -> {
                    throw new IOException("backend error");
                }, config)
        );

        assertEquals("backend error", ex.getMessage());
    }

    @Test
    void checkedExceptionFromInvocationIsPropagatedBeforeDeadline() {
        // §4: a checked exception (other than timeout) is propagated directly.
        TimeoutConfig config = new TimeoutConfig(500, ChronoUnit.MILLIS);

        assertThrows(IllegalStateException.class, () ->
                TimeoutEngine.execute(() -> {
                    throw new IllegalStateException("state error");
                }, config)
        );
    }

    @Test
    void anAsynchronousInvocationRunsOffTheCarriers() throws Exception {
        TimeoutConfig config = new TimeoutConfig(5, ChronoUnit.SECONDS);

        assertEquals(false, TimeoutEngine.execute(() -> Thread.currentThread().isVirtual(), config, true));
    }

    @Test
    void beyondTheBoundOfPlatformThreadsAnAsynchronousInvocationRunsOnAVirtualOne() throws Exception {
        TimeoutConfig config = new TimeoutConfig(5, ChronoUnit.SECONDS);
        int taken = TimeoutThreads.PLATFORM_INVOCATIONS.drainPermits();
        try {
            assertEquals(true, TimeoutEngine.execute(() -> Thread.currentThread().isVirtual(), config, true));
        } finally {
            TimeoutThreads.PLATFORM_INVOCATIONS.release(taken);
        }
    }

    @Test
    void anAsynchronousInvocationGivesItsPlatformThreadPermitBack() throws Exception {
        TimeoutConfig config = new TimeoutConfig(5, ChronoUnit.SECONDS);
        int before = TimeoutThreads.PLATFORM_INVOCATIONS.availablePermits();

        assertThrows(IllegalStateException.class, () -> TimeoutEngine.execute(() -> {
            throw new IllegalStateException("fails");
        }, config, true));

        assertEquals(before, TimeoutThreads.PLATFORM_INVOCATIONS.availablePermits());
    }

    @Test
    void timeoutConfigDefaultIs1000ms() {
        // Verify the DEFAULT constant (spec value §4).
        assertEquals(1_000L, TimeoutConfig.DEFAULT.value());
        assertEquals(ChronoUnit.MILLIS, TimeoutConfig.DEFAULT.unit());
    }

    @Test
    void timeoutConfigRejectsANegativeValue() {
        assertThrows(IllegalArgumentException.class, () -> new TimeoutConfig(-1, ChronoUnit.MILLIS));
    }

    /**
     * MP FT 4.1, {@code Timeout.value}: "The value must be greater than or equal to 0. 0 means no timeout configured"
     * (BUG-20261205-51). The invocation runs on the calling thread, asynchronous or not: there is nothing to watch.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void zeroIsNoTimeout(boolean asyncCall) throws Exception {
        TimeoutConfig none = new TimeoutConfig(0, ChronoUnit.MILLIS);

        Object ranOn = TimeoutEngine.execute(Thread::currentThread, none, asyncCall);

        assertSame(Thread.currentThread(), ranOn);
    }

    @Test
    void timeoutConfigDurationIsCoherent() {
        TimeoutConfig config = new TimeoutConfig(2, ChronoUnit.SECONDS);

        assertEquals(2_000L, config.duration().toMillis());
    }

    private static final ThreadLocal<String> CALLER_CONTEXT = new ThreadLocal<>();
    private static final ScopedValue<String> CALLER_SCOPE = ScopedValue.newInstance();

    /**
     * A synchronous guarded method runs on the caller's thread: it sees the caller's context, the OpenTelemetry
     * context or a request's scoped values, so a REST client call it makes stays in the caller's trace (heisenberg
     * BUG-015).
     */
    @Test
    void aSynchronousMethodRunsWithTheCallersContext() throws Exception {
        TimeoutConfig config = new TimeoutConfig(500, ChronoUnit.MILLIS);
        CALLER_CONTEXT.set("trace-42");
        try {
            Object seen = ScopedValue.where(CALLER_SCOPE, "request-7").call(() -> TimeoutEngine.execute(
                    () -> CALLER_CONTEXT.get() + "/" + (CALLER_SCOPE.isBound() ? CALLER_SCOPE.get() : null), config));

            assertEquals("trace-42/request-7", seen);
        } finally {
            CALLER_CONTEXT.remove();
        }
    }

    /** The interruption that ends a timed-out method does not outlive it: the caller's thread is not left interrupted. */
    @Test
    void aTimedOutMethodLeavesTheCallerNotInterrupted() {
        TimeoutConfig config = new TimeoutConfig(50, ChronoUnit.MILLIS);

        assertThrows(TimeoutException.class, () -> TimeoutEngine.execute(() -> {
            new java.util.concurrent.CountDownLatch(1).await(); // blocks until the watchdog interrupts it
            return "too-late";
        }, config));
        org.junit.jupiter.api.Assertions.assertFalse(Thread.currentThread().isInterrupted());
    }

    /** A method that ignores the interruption and returns after the deadline still times out (§4.1.2). */
    @Test
    void aMethodReturningAfterTheDeadlineTimesOut() {
        TimeoutConfig config = new TimeoutConfig(50, ChronoUnit.MILLIS);

        assertThrows(TimeoutException.class, () -> TimeoutEngine.execute(() -> {
            long end = System.nanoTime() + 300_000_000L;
            while (System.nanoTime() < end) {
                Thread.onSpinWait();
            }
            return "late";
        }, config));
        org.junit.jupiter.api.Assertions.assertFalse(Thread.currentThread().isInterrupted());
    }
}
