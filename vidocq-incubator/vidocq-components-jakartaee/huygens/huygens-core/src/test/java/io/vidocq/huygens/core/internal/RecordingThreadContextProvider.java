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
package io.vidocq.huygens.core.internal;

import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextRestorer;
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * A fake thread context for tests: a {@link ThreadLocal} string, captured on the
 * submitting thread and applied/restored around the execution of a task. The event
 * log records capture/begin/end so tests can assert ordering and exactly-once
 * restoration. Public with a public no-arg constructor so that ServiceLoader can
 * instantiate it in the discovery test.
 */
public final class RecordingThreadContextProvider implements ThreadContextProvider {

    public static final String TYPE = "Recording";

    private final String type;
    public final ThreadLocal<String> state = new ThreadLocal<>();
    public final List<String> events;
    /** The execution properties of the last capture, for the proxy tests. */
    public volatile Map<String, String> lastProps;

    /** ServiceLoader constructor. */
    public RecordingThreadContextProvider() {
        this(TYPE, Collections.synchronizedList(new ArrayList<>()));
    }

    public RecordingThreadContextProvider(String type, List<String> events) {
        this.type = type;
        this.events = events;
    }

    @Override
    public String getThreadContextType() {
        return type;
    }

    @Override
    public ThreadContextSnapshot currentContext(Map<String, String> props) {
        lastProps = props;
        String captured = state.get();
        events.add("capture=" + captured);
        return () -> {
            String previous = state.get();
            state.set(captured);
            events.add("begin=" + captured);
            return new ThreadContextRestorer() {
                private boolean ended;

                @Override
                public void endContext() {
                    if (ended) {
                        throw new IllegalStateException("endContext invoked twice");
                    }
                    ended = true;
                    events.add("end=" + captured);
                    state.set(previous);
                }
            };
        };
    }

    @Override
    public ThreadContextSnapshot clearedContext(Map<String, String> props) {
        return () -> {
            String previous = state.get();
            state.set(null);
            return () -> state.set(previous);
        };
    }
}
