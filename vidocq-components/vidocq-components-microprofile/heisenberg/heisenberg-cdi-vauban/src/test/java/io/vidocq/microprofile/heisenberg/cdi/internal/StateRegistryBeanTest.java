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
package io.vidocq.microprofile.heisenberg.cdi.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.vidocq.microprofile.heisenberg.internal.Circuit;
import io.vidocq.microprofile.heisenberg.internal.CircuitBreakerState;
import org.junit.jupiter.api.Test;

/** The circuits of the application: one per bean class and method, closed at first (MP FT 4.1, Lifecycle). */
class StateRegistryBeanTest {

    private static final String BEAN = "io.example.Service";
    private static final String METHOD = "call";

    private final StateRegistryBean registry = new StateRegistryBean();

    @Test
    void aCircuitStartsClosedAndIsSharedByItsCallers() {
        Circuit circuit = registry.circuit(BEAN, METHOD);

        assertEquals(CircuitBreakerState.CLOSED, circuit.state());
        assertSame(circuit, registry.circuit(BEAN, METHOD));
    }

    @Test
    void circuitsAreKeyedByBeanClassAndMethod() {
        Circuit circuit = registry.circuit(BEAN, METHOD);

        assertNotSame(circuit, registry.circuit(BEAN, "other"));
        assertNotSame(circuit, registry.circuit("io.example.Other", METHOD));
    }
}
