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
package io.vidocq.jakartaee.huygens.core.internal;

import jakarta.enterprise.concurrent.ContextServiceDefinition;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextRestorer;
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import java.util.Map;

/**
 * The built-in provider of the {@link ContextServiceDefinition#APPLICATION Application}
 * thread context type: the thread context class loader. It is built in, not loaded as
 * a service, so that a context service always has a class loader to propagate or clear.
 */
final class ApplicationContextProvider implements ThreadContextProvider {

    @Override
    public String getThreadContextType() {
        return ContextServiceDefinition.APPLICATION;
    }

    @Override
    public ThreadContextSnapshot currentContext(Map<String, String> props) {
        return new ApplicationSnapshot(Thread.currentThread().getContextClassLoader());
    }

    @Override
    public ThreadContextSnapshot clearedContext(Map<String, String> props) {
        return new ApplicationSnapshot(ClassLoader.getSystemClassLoader());
    }

    /** A class loader captured from a thread, applied by setting it on the current thread. */
    private record ApplicationSnapshot(ClassLoader classLoader) implements ThreadContextSnapshot {

        @Override
        public ThreadContextRestorer begin() {
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            thread.setContextClassLoader(classLoader);
            return new ThreadContextRestorer() {
                private boolean ended;

                @Override
                public void endContext() {
                    if (ended) {
                        throw new IllegalStateException("endContext already invoked");
                    }
                    ended = true;
                    thread.setContextClassLoader(previous);
                }
            };
        }
    }
}
