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
package io.vidocq.jakartaee.foy.internal.bridge;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Takeover;
import io.vidocq.jakartaee.foy.internal.container.ContextLoaderScope;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketConnector;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketUpgradeHandler;

/**
 * The WebSocket protocol of the transport, which the one that deploys the application gives
 * ({@code DeployOptions.withWebSockets}): foy-core speaks HTTP alone, through chappe-api.
 */
public interface WebSocketTransport {

    /**
     * The answer that hands the connection of {@code handshake} over to {@code handler}.
     *
     * @param context   the context that called {@code upgrade}: its undeploy closes the connection
     * @param loader    the context class loader of the handler and of its listener
     * @param handshake the request the bridge received
     * @param headers   those the application set
     * @throws IllegalArgumentException when the subprotocol or a header cannot be sent
     */
    Takeover upgrade(WebSocketUpgradeHandler handler, VidocqServletContext context, ClassLoader loader,
                     Request handshake, Headers headers);

    /** What opens the client connections of the application of {@code context}: its undeploy closes them. */
    WebSocketConnector connector(VidocqServletContext context);

    /**
     * Destroys the handler of a connection that never opens, so that it releases what the handshake prepared. A
     * failure is logged: the answer to the client does not depend on it.
     */
    static void abandon(WebSocketUpgradeHandler handler, ClassLoader loader) {
        try (var _ = ContextLoaderScope.enter(loader)) {
            handler.destroy();
        } catch (RuntimeException e) {
            System.getLogger(WebSocketTransport.class.getName())
                    .log(System.Logger.Level.WARNING, "the destroy() of a WebSocket upgrade handler failed", e);
        }
    }
}
