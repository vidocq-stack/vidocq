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

import io.vidocq.vauban.core.container.VaubanContainer;
import io.vidocq.vauban.core.context.RequestContext;
import io.vidocq.vauban.webcontexts.SessionStore;
import io.vidocq.vauban.webcontexts.WebContexts;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextRestorer;
import jakarta.enterprise.concurrent.spi.ThreadContextSnapshot;
import java.util.Map;

/**
 * H2 (PLAN.md): the Vauban engine adapter — a {@link ThreadContextProvider} that
 * propagates the CDI request and session contexts. The application context is
 * container-wide and always active, so there is nothing to capture for it.
 *
 * <p>Capture runs on the submitting thread ({@link #currentContext(Map)}): the active
 * request (Vauban's {@link RequestContext#captureRequest()}, which shares its instances)
 * and the bound session ({@link WebContexts#currentSession()}). {@link #begin()} binds
 * them on the execution thread and the returned restorer puts the previous bindings
 * back. A {@code null} capture means "no context was active on the submitter", and the
 * task then runs with none — {@link #clearedContext(Map)} is that same snapshot.
 *
 * <p>Discovered through {@link java.util.ServiceLoader}: the {@code provides} directive
 * of the module descriptor for the module path, {@code META-INF/services} for the
 * class path.
 */
public final class VaubanThreadContextProvider implements ThreadContextProvider {

    /** This provider's own context-type identifier (the built-in constants are reserved). */
    public static final String TYPE = "CDI";

    @Override
    public String getThreadContextType() {
        return TYPE;
    }

    @Override
    public ThreadContextSnapshot currentContext(Map<String, String> props) {
        return new CdiSnapshot(captureRequest(), WebContexts.currentSession());
    }

    @Override
    public ThreadContextSnapshot clearedContext(Map<String, String> props) {
        return new CdiSnapshot(null, null);
    }

    private static RequestContext.CapturedRequest captureRequest() {
        var container = VaubanContainer.current();
        return container != null ? container.requestContext().captureRequest() : null;
    }

    /**
     * The captured CDI contexts. {@code null} request or session means "none was active
     * on the submitting thread", and binding clears whatever the execution thread had.
     */
    private record CdiSnapshot(RequestContext.CapturedRequest request, SessionStore session)
            implements ThreadContextSnapshot {

        @Override
        public ThreadContextRestorer begin() {
            var container = VaubanContainer.current();
            var previousRequest = container != null
                    ? container.requestContext().bindRequest(request) : null;
            var previousSession = WebContexts.currentSession();
            if (session == null) {
                WebContexts.deactivateSession();
            } else {
                WebContexts.activateSession(session);
            }
            return () -> {
                if (container != null) {
                    container.requestContext().bindRequest(previousRequest);
                }
                if (previousSession == null) {
                    WebContexts.deactivateSession();
                } else {
                    WebContexts.activateSession(previousSession);
                }
            };
        }
    }
}
