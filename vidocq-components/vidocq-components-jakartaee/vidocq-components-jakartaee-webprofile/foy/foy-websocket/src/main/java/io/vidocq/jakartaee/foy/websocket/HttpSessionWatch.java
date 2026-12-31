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
package io.vidocq.jakartaee.foy.websocket;

import io.vidocq.jakartaee.foy.spi.session.SessionWatch;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;

/**
 * Tells the WebSocket container of a web application when one of its HTTP sessions ends, logs out or changes its id,
 * so that the WebSocket sessions authenticated under it close with 1008 when it ends or logs out (Jakarta WebSocket
 * 2.2 section 7.2, BUG-20261212-10, BUG-20261212-11). One listener for the whole application: no thread, no polling.
 * As a {@link SessionWatch}, Foy tells it of each event before the application's session listeners, so that none of
 * them can make it miss one (BUG-20261216-02). It also tells {@link FoyContainerProvider} when the application ends.
 */
final class HttpSessionWatch implements SessionWatch, ServletContextListener {

    private final FoyServerContainer container;

    HttpSessionWatch(FoyServerContainer container) {
        this.container = container;
    }

    @Override
    public void sessionDestroyed(HttpSessionEvent event) {
        container.httpSessionEnded(event.getSession());
    }

    @Override
    public void sessionIdChanged(HttpSessionEvent event, String oldSessionId) {
        container.httpSessionIdChanged(oldSessionId, event.getSession().getId());
    }

    @Override
    public void loggedOut(HttpSession session) {
        container.httpSessionLoggedOut(session);
    }

    @Override
    public void contextDestroyed(ServletContextEvent event) {
        FoyContainerProvider.undeployed(event.getServletContext().getClassLoader(), container);
    }
}
