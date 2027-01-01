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
package io.vidocq.jakartaee.huygens.core;

import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextRestorer;
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The thread context provider of the tests: one {@link ThreadLocal} value under
 * the type {@value #TYPE}, declared as a service in
 * {@code META-INF/services/jakarta.enterprise.concurrent.spi.ThreadContextProvider}.
 * A snapshot whose captured value is {@code "fail"} refuses to begin, to exercise
 * the handling of a begin that throws.
 */
public class TestThreadContextProvider implements ThreadContextProvider {

    public static final String TYPE = "Test";
    public static final ThreadLocal<String> VALUE = new ThreadLocal<>();
    /** {@code "begin:<value>"}/{@code "end:<value>"} of every snapshot begun, on any thread. */
    public static final List<String> EVENTS = Collections.synchronizedList(new ArrayList<>());

    private static final AtomicInteger IDS = new AtomicInteger();

    public TestThreadContextProvider() {
        // The ServiceLoader instantiates the provider through this constructor.
    }

    @Override
    public String getThreadContextType() {
        return TYPE;
    }

    @Override
    public ThreadContextSnapshot currentContext(Map<String, String> props) {
        return new Snapshot(VALUE.get());
    }

    @Override
    public ThreadContextSnapshot clearedContext(Map<String, String> props) {
        return new Snapshot(null);
    }

    private static final class Snapshot implements ThreadContextSnapshot {

        private final String value;
        private final int id = IDS.incrementAndGet();

        private Snapshot(String value) {
            this.value = value;
        }

        @Override
        public ThreadContextRestorer begin() {
            EVENTS.add("begin:" + value);
            if ("fail".equals(value)) {
                throw new IllegalStateException("The begin of snapshot " + id + " fails");
            }
            String previous = VALUE.get();
            VALUE.set(value);
            return new ThreadContextRestorer() {
                private boolean ended;

                @Override
                public void endContext() {
                    if (ended) {
                        throw new IllegalStateException("endContext already invoked on snapshot " + id);
                    }
                    ended = true;
                    EVENTS.add("end:" + value);
                    VALUE.set(previous);
                }
            };
        }
    }
}
