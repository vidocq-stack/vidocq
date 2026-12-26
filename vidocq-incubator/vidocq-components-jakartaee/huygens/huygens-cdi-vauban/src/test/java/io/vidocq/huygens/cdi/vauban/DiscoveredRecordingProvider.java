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
package io.vidocq.huygens.cdi.vauban;

import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import java.util.Map;

/**
 * A fake thread context discovered through {@link java.util.ServiceLoader} in the
 * adapter tests (listed in the test resources' {@code META-INF/services}), so a test
 * can observe what a managed resource captured: the state is a static {@link ThreadLocal}
 * every discovered instance shares. Public with a public no-arg constructor, as
 * ServiceLoader requires.
 */
public final class DiscoveredRecordingProvider implements ThreadContextProvider {

    static final String TYPE = "DiscoveredRecording";

    /** The state every discovered instance captures and applies. */
    static final ThreadLocal<String> STATE = new ThreadLocal<>();

    @Override
    public String getThreadContextType() {
        return TYPE;
    }

    @Override
    public ThreadContextSnapshot currentContext(Map<String, String> props) {
        String captured = STATE.get();
        return () -> {
            String previous = STATE.get();
            STATE.set(captured);
            return () -> STATE.set(previous);
        };
    }

    @Override
    public ThreadContextSnapshot clearedContext(Map<String, String> props) {
        return () -> {
            String previous = STATE.get();
            STATE.set(null);
            return () -> STATE.set(previous);
        };
    }
}
