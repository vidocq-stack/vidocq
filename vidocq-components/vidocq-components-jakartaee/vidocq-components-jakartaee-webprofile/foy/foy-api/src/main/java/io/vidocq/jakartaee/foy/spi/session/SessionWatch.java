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
package io.vidocq.jakartaee.foy.spi.session;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionIdListener;
import jakarta.servlet.http.HttpSessionListener;

/**
 * A session listener of a container module that must hear the end of a login whatever the application's listeners
 * do: the WebSocket container, which closes the WebSockets a session authenticated when that session ends or logs
 * out (Jakarta WebSocket 2.2 section 7.2).
 *
 * <p>Added with {@code ServletContext.addListener} like any session listener, it is told that a session was created,
 * changed its id or is destroyed <em>before</em> the application's session listeners, so that none of them, by
 * throwing or failing, keeps it from hearing the event. It is also told of a logout that keeps the session
 * ({@code HttpServletRequest.logout()} without an invalidation), which the Servlet API reports to no listener.</p>
 *
 * <p>One that is also a {@code ServletContextListener} is told that the context ended <em>after</em> the application's
 * listeners, and when a deployment fails after the watch was added; it is not told that the context starts.</p>
 */
public interface SessionWatch extends HttpSessionListener, HttpSessionIdListener {

    /**
     * {@code session} no longer holds the login it held, and stays valid: {@code HttpServletRequest.logout()} ran on
     * a request of {@code session} (even when the logout of the authentication runtime failed), or a login as
     * another caller replaces it. Called on the thread of that request, after the logout cleared the identity of the
     * session, and before a new login stores its own. Does nothing by default.
     *
     * @param session the session of the request that logged out
     */
    default void loggedOut(HttpSession session) {
        // A watch that does not follow logins has nothing to do.
    }
}
