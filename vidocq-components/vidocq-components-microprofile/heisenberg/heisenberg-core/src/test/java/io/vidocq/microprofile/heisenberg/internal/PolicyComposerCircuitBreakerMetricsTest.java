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

import io.vidocq.microprofile.heisenberg.api.FtMetricsRecorder;
import io.vidocq.microprofile.heisenberg.api.FtMetricsRecorder.CBCallResult;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.eclipse.microprofile.faulttolerance.CircuitBreaker;
import org.eclipse.microprofile.faulttolerance.exceptions.CircuitBreakerOpenException;
import org.junit.jupiter.api.Test;

/** What the metrics recorder hears from a circuit breaker (MP FT 4.1, Metrics added for {@code @CircuitBreaker}). */
class PolicyComposerCircuitBreakerMetricsTest {

    static class Service {
        @CircuitBreaker(requestVolumeThreshold = 1, delay = 0)
        String call() {
            return "ok";
        }
    }

    private final List<String> recorded = Collections.synchronizedList(new ArrayList<>());
    private final CircuitBreakerStateRegistry registry = new CircuitBreakerEngineTest.TestRegistry();

    private final FtMetricsRecorder recorder = (FtMetricsRecorder) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[] {FtMetricsRecorder.class}, (proxy, method, args) -> {
                if ("recordCircuitBreakerCall".equals(method.getName())) {
                    recorded.add(String.valueOf(args[2]));
                } else if ("notifyCircuitBreakerStateChange".equals(method.getName())) {
                    recorded.add(args[2] + ">" + args[3]);
                }
                return null;
            });

    private Object call(PolicyComposer.Invocation invocation) throws Exception {
        Method method = Service.class.getDeclaredMethod("call");
        return PolicyComposer.invoke(invocation, new Service(), method, new Object[0], registry, null, recorder);
    }

    private void assertFails() {
        assertThrows(IllegalStateException.class, () -> call(() -> {
            throw new IllegalStateException("down");
        }));
    }

    /** A trial call makes two transitions; the time the trial takes is time spent half-open (BUG-20261205-52). */
    @Test
    void aTrialCallTellsBothItsTransitions() throws Exception {
        assertFails();
        assertFails();
        assertEquals("ok", call(() -> "ok"));

        assertEquals(List.of("CLOSED>OPEN", "FAILURE", "OPEN>HALF_OPEN", "HALF_OPEN>OPEN", "FAILURE",
                "OPEN>HALF_OPEN", "HALF_OPEN>CLOSED", "SUCCESS"), recorded);
    }

    /** "circuitBreakerOpen - the method did not run because the circuit breaker was in open or half-open state". */
    @Test
    void aCallRefusedByAHalfOpenCircuitIsRecordedAsCircuitBreakerOpen() throws Exception {
        assertFails();
        recorded.clear();

        Object result = call(() -> {
            assertThrows(CircuitBreakerOpenException.class, () -> call(() -> "never"));
            return "trial";
        });

        assertEquals("trial", result);
        assertEquals(List.of("OPEN>HALF_OPEN", CBCallResult.CIRCUIT_BREAKER_OPEN.name(), "HALF_OPEN>CLOSED",
                CBCallResult.SUCCESS.name()), recorded);
    }
}
