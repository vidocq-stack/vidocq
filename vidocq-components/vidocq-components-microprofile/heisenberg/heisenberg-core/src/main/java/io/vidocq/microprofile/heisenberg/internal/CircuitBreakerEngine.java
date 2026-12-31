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

import org.eclipse.microprofile.faulttolerance.exceptions.CircuitBreakerOpenException;

/**
 * {@code @CircuitBreaker} engine: runs an invocation the {@link Circuit} of its method admits, and records its outcome.
 *
 * <p>The circuit is shared by all the instances of a bean and comes from the {@link CircuitBreakerStateRegistry}.
 * MP FT 4.1, Circuit Breaker.</p>
 */
public final class CircuitBreakerEngine {

    private final CircuitBreakerConfig config;
    private final CircuitBreakerStateRegistry registry;

    public CircuitBreakerEngine(CircuitBreakerConfig config, CircuitBreakerStateRegistry registry) {
        this.config = config;
        this.registry = registry;
    }

    /** As {@link #execute(PolicyComposer.Invocation, String, String, Circuit.Listener)}, with nobody to tell. */
    public Object execute(PolicyComposer.Invocation invocation, String beanClass, String methodName) throws Exception {
        return execute(invocation, beanClass, methodName, Circuit.Listener.NONE);
    }

    /**
     * Executes the invocation with circuit-breaker protection.
     *
     * @param invocation   the invocation to protect
     * @param beanClass    bean class
     * @param methodName   method name
     * @param listener     told of the transitions this call makes
     * @return invocation result
     * @throws CircuitBreakerOpenException if the circuit refuses the call: it is open, or half-open with its trial
     *                                     calls running
     * @throws Exception                   if the invocation fails
     */
    public Object execute(PolicyComposer.Invocation invocation, String beanClass, String methodName,
                          Circuit.Listener listener) throws Exception {
        Circuit circuit = registry.circuit(beanClass, methodName);
        Circuit.Stay admittedIn = circuit.admit(config, listener);
        Object result;
        try {
            result = invocation.proceed();
        } catch (Throwable thrown) { // NOSONAR java:S1181 - rethrown at once: failOn and skipOn may name an Error
            circuit.recordOutcome(admittedIn, isFailure(thrown, config), config, listener);
            throw thrown;
        }
        circuit.recordOutcome(admittedIn, false, config, listener);
        return result;
    }

    /**
     * Whether what the method threw is a failure. MP FT 4.1, "Configuring which exceptions are considered a failure":
     * a success if it is assignable to a type of {@code skipOn}, a failure if it is to a type of {@code failOn},
     * otherwise a success.
     */
    static boolean isFailure(Throwable thrown, CircuitBreakerConfig config) {
        return !matchesAny(thrown, config.skipOn()) && matchesAny(thrown, config.failOn());
    }

    private static boolean matchesAny(Throwable thrown, Class<? extends Throwable>[] types) {
        for (Class<? extends Throwable> type : types) {
            if (type.isInstance(thrown)) {
                return true;
            }
        }
        return false;
    }
}
