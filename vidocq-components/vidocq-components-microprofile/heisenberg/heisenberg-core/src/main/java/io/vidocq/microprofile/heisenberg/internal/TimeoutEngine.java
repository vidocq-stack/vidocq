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

import java.time.Duration;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException;

/**
 * {@code @Timeout} engine. MP FT 4.1 §4.
 *
 * <p>A synchronous invocation runs on the caller's thread, so it keeps the caller's context: thread locals such as
 * the OpenTelemetry context, scoped values, the request context (BUG-015). A timer interrupts the caller at the
 * deadline (best effort); the interruption is cleared before {@code TimeoutException} is thrown, so it never outlives
 * the invocation. An asynchronous invocation, whose caller has already returned, is run on a thread of its own,
 * joined until the deadline. When that wait is interrupted, which is what cancelling the caller's future with
 * interruption does, the thread that runs the method is interrupted in turn.</p>
 *
 * <p>A method that ignores the interrupt and burns CPU must not keep the timeout from being noticed: which thread
 * runs what, and the platform threads this takes, are documented in {@link TimeoutThreads}.</p>
 *
 * <p><strong>Note:</strong> The target implementation remains {@code StructuredTaskScope}
 * (JEP 505), which guarantees cancellation of child threads when the scope is closed. This
 * implementation will migrate as soon as the API leaves the preview period (Java 26+).</p>
 */
public final class TimeoutEngine {

    private TimeoutEngine() {}

    /**
     * Executes the invocation with a timeout.
     *
     * @param invocation the invocation to protect
     * @param config     the timeout configuration
     * @return the invocation result
     * @throws TimeoutException if the deadline is exceeded (MP FT {@code TimeoutException})
     * @throws Exception        if the invocation throws an exception before the deadline
     */
    public static Object execute(PolicyComposer.Invocation invocation, TimeoutConfig config) throws Exception {
        return execute(invocation, config, false);
    }

    /**
     * Executes the invocation with a timeout.
     *
     * @param invocation     the invocation to protect
     * @param config         the timeout configuration
     * @param asyncCall      {@code true} if called from the async wrapper (the caller
     *                       has already returned, so it must not be blocked past the
     *                       deadline). {@code false} = sync: §4.1.2 requires waiting for
     *                       the method's actual completion (uninterruptible) before throwing
     *                       the {@link TimeoutException}.
     */
    public static Object execute(PolicyComposer.Invocation invocation, TimeoutConfig config, boolean asyncCall) throws Exception {
        Duration timeout = config.duration();
        if (timeout.isZero()) {
            return invocation.proceed(); // "0 means no timeout configured" (MP FT 4.1, Timeout.value)
        }
        if (!asyncCall) {
            return onCallerThread(invocation, timeout);
        }
        AtomicReference<Object> resultRef = new AtomicReference<>();
        AtomicReference<Throwable> errorRef = new AtomicReference<>();

        Thread thread = TimeoutThreads.startInvocation(() -> {
            try {
                resultRef.set(invocation.proceed());
            } catch (Throwable t) { // NOSONAR java:S1181 - kept and rethrown on the caller thread: the guarded method may throw an Error
                errorRef.set(t);
            }
        });

        boolean completed;
        try {
            completed = thread.join(timeout);
        } catch (InterruptedException interrupted) {
            // The caller's future was cancelled with interruption: the thread that runs the method is not the one
            // interrupted, it is this one's child. Stop it, so that the method ends and its bulkhead permit comes back.
            thread.interrupt();
            throw interrupted;
        }

        if (!completed) {
            // The deadline has passed: interrupt the thread (best effort).
            // Interruptible blocking operations (Thread.sleep, NIO I/O) will be cancelled.
            thread.interrupt();

            // Async mode only (a synchronous invocation runs on the caller's thread, above): control is
            // returned at once, the asynchronous virtual thread already carries the wait.
            throw new TimeoutException(
                    "Invocation timed out after " + timeout.toMillis() + " ms"
            );
        }

        // The thread completed in time: Thread.join() provides happens-before.
        Throwable error = errorRef.get();
        if (error != null) {
            throw Failures.asException(error);
        }

        return resultRef.get();
    }

    private static final int RUNNING = 0;
    private static final int DONE = 1;
    private static final int TIMED_OUT = 2;

    /**
     * Runs {@code invocation} on the caller's thread, which the timer interrupts at the deadline. §4.1.2: the caller
     * waits for the method to end, then gets {@code TimeoutException} if the deadline passed first, whatever the method
     * returned.
     */
    private static Object onCallerThread(PolicyComposer.Invocation invocation, Duration timeout) throws Exception {
        long nanos = TimeUnit.NANOSECONDS.convert(timeout);
        long deadline = System.nanoTime() + nanos;
        Thread caller = Thread.currentThread();
        AtomicInteger state = new AtomicInteger(RUNNING);
        AtomicBoolean interrupted = new AtomicBoolean();
        ScheduledFuture<Void> watch = TimeoutThreads.schedule(() -> {
            if (state.compareAndSet(RUNNING, TIMED_OUT)) {
                caller.interrupt();
                interrupted.set(true);
            }
        }, nanos);
        Object result;
        try {
            result = invocation.proceed();
        } catch (Throwable t) { // NOSONAR java:S1181 - rethrown through Failures.asException unless the timeout fired: the guarded method may throw an Error
            if (timedOut(state, interrupted, watch, deadline)) {
                throw timeoutException(timeout);
            }
            throw Failures.asException(t);
        }
        if (timedOut(state, interrupted, watch, deadline)) {
            throw timeoutException(timeout);
        }
        return result;
    }

    /**
     * Ends the watch: {@code false} when the invocation ended first; {@code true} when the deadline passed first, once
     * the caller's interruption is cleared. The clock decides when the timer has not run yet.
     */
    private static boolean timedOut(AtomicInteger state, AtomicBoolean interrupted, ScheduledFuture<Void> watch,
                                    long deadline) {
        boolean late = System.nanoTime() - deadline >= 0;
        if (state.compareAndSet(RUNNING, DONE)) {
            watch.cancel(false);
            return late;
        }
        // The deadline passed: the timer is between its state change and the interrupt it sends this thread, a
        // few instructions. Wait for the interrupt to be sent, then clear it.
        while (!interrupted.get()) {
            Thread.onSpinWait();
        }
        Thread.interrupted();
        return true;
    }

    private static TimeoutException timeoutException(Duration timeout) {
        return new TimeoutException("Invocation timed out after " + timeout.toMillis() + " ms");
    }
}
