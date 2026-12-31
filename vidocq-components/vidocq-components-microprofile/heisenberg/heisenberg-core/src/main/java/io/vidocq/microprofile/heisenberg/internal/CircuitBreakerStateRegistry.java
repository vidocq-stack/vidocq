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

/**
 * Holds the circuits of an application, one per guarded method.
 *
 * <p>MP FT 4.1, Circuit Breaker, Lifecycle: "This state is a singleton, irrespective of the lifecycle of the bean that
 * uses the {@code @CircuitBreaker} annotation", "uniquely identified by the combination of the bean class and the
 * method object". The implementation is the {@code StateRegistryBean} of heisenberg-cdi-vauban.</p>
 */
@FunctionalInterface
public interface CircuitBreakerStateRegistry {

    /** The circuit of a guarded method: closed the first time it is asked for, the same one for every caller since. */
    Circuit circuit(String beanClass, String methodName);
}
