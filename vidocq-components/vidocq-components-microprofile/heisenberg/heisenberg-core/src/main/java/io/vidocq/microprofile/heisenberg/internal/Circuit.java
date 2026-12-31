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
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.faulttolerance.exceptions.CircuitBreakerOpenException;

/**
 * The circuit of one guarded method, shared by all its callers: its state, and the records that state needs.
 *
 * <p>A call asks to be {@linkplain #admit admitted} before it runs the method, and its outcome is
 * {@linkplain #recordOutcome recorded} when it ends. The lock covers these two steps only, a few instructions each:
 * none is held while the method runs.</p>
 *
 * <p>MP FT 4.1, Circuit Breaker: "Circuit breaker state transitions will reset the Circuit Breaker's records." A
 * transition therefore starts a new {@link Stay}, and the outcome of a call admitted during a former one is dropped:
 * a call that started before the circuit opened and fails late neither reopens a half-open circuit nor takes one of
 * its trial calls.</p>
 */
public final class Circuit {

    /** Told of each transition, once, in the order they happen. It runs under the circuit's lock: it must not block. */
    @FunctionalInterface
    public interface Listener {
        Listener NONE = (from, to) -> { };

        void stateChanged(CircuitBreakerState from, CircuitBreakerState to);
    }

    /** One stay of the circuit in a state, with the records of that state. Guarded by the circuit's lock. */
    static final class Stay {
        private final CircuitBreakerState state;
        private final long since;

        /** CLOSED: the last outcomes, oldest first, {@code true} for a failure. */
        private final Deque<Boolean> window = new ArrayDeque<>();
        private int failures;

        /** HALF_OPEN: the trial calls admitted, and those that succeeded. */
        private int trials;
        private int successes;

        Stay(CircuitBreakerState state, long since) {
            this.state = state;
            this.since = since;
        }

        private void add(boolean failure, int windowSize) {
            window.addLast(failure);
            failures += failure ? 1 : 0;
            while (window.size() > windowSize) {
                failures -= Boolean.TRUE.equals(window.removeFirst()) ? 1 : 0;
            }
        }

        private boolean reaches(double failureRatio, int windowSize) {
            // With a ratio of 0, the circuit opens at the first failure, not on a window of successes.
            return window.size() >= windowSize && failures > 0 && failures / (double) window.size() >= failureRatio;
        }
    }

    private final String name;
    private final LongSupplier nanoClock;
    private final ReentrantLock lock = new ReentrantLock();
    /** Written under the lock; read without it to admit a call of a closed circuit, which changes nothing. */
    private final AtomicReference<Stay> stay = new AtomicReference<>();

    /** A closed circuit; {@code name} is the guarded method, for the message of a refused call. */
    public Circuit(String name) {
        this(name, System::nanoTime);
    }

    Circuit(String name, LongSupplier nanoClock) {
        this.name = name;
        this.nanoClock = nanoClock;
        this.stay.set(new Stay(CircuitBreakerState.CLOSED, nanoClock.getAsLong()));
    }

    public CircuitBreakerState state() {
        return stay.get().state;
    }

    /**
     * Admits a call, or refuses it: an open circuit refuses until its delay has elapsed, then becomes half-open; a
     * half-open circuit admits {@code successThreshold} calls, "the number of trial calls which are allowed when the
     * circuit breaker is half-open", and refuses the others until these have ended.
     *
     * <p>An admitted call must be {@linkplain #recordOutcome recorded}, however it ends. A trial call that never ends
     * keeps the circuit half-open: {@code @Timeout}, which runs inside the circuit breaker, is what bounds it.</p>
     *
     * @return the stay to record the outcome in
     * @throws CircuitBreakerOpenException if the call is refused
     */
    Stay admit(CircuitBreakerConfig config, Listener listener) {
        Stay current = stay.get();
        if (current.state == CircuitBreakerState.CLOSED) {
            return current;
        }
        String refusal;
        lock.lock();
        try {
            Duration left = timeLeftOpen(config);
            if (state() == CircuitBreakerState.OPEN && !left.isPositive()) {
                enter(CircuitBreakerState.HALF_OPEN, listener);
            }
            current = stay.get();
            if (current.state == CircuitBreakerState.CLOSED) {
                return current;
            }
            if (current.state == CircuitBreakerState.HALF_OPEN && current.trials < config.successThreshold()) {
                current.trials++;
                return current;
            }
            refusal = current.state == CircuitBreakerState.OPEN
                    ? " (will retry in " + left.toMillis() + " ms)"
                    : " (successThreshold=" + config.successThreshold() + ": its trial calls are running)";
        } finally {
            lock.unlock();
        }
        throw new CircuitBreakerOpenException("Circuit breaker is " + current.state + " for " + name + refusal);
    }

    /** Records the outcome of a call admitted during {@code admittedIn}, and makes the transition it leads to. */
    void recordOutcome(Stay admittedIn, boolean failure, CircuitBreakerConfig config, Listener listener) {
        lock.lock();
        try {
            if (stay.get() != admittedIn) {
                return; // admitted before a transition, which reset the records
            }
            if (admittedIn.state == CircuitBreakerState.CLOSED) {
                admittedIn.add(failure, config.requestVolumeThreshold());
                if (admittedIn.reaches(config.failureRatio(), config.requestVolumeThreshold())) {
                    enter(CircuitBreakerState.OPEN, listener);
                }
            } else if (failure) {
                enter(CircuitBreakerState.OPEN, listener);
            } else {
                admittedIn.successes++;
                if (admittedIn.successes >= config.successThreshold()) {
                    enter(CircuitBreakerState.CLOSED, listener);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private Duration timeLeftOpen(CircuitBreakerConfig config) {
        return config.delayDuration().minusNanos(nanoClock.getAsLong() - stay.get().since);
    }

    private void enter(CircuitBreakerState next, Listener listener) {
        CircuitBreakerState previous = state();
        stay.set(new Stay(next, nanoClock.getAsLong()));
        listener.stateChanged(previous, next);
    }
}
