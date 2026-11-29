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
package io.vidocq.runtime.it.foywebsocket;

import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;

/**
 * A programmatic endpoint that tells the client, as soon as the session opens, how the session sees it: the
 * remote address of its user properties, {@code isSecure()} and the request URI.
 */
public class ViewEndpoint extends Endpoint {

    /** The user property of the remote address (Jakarta WebSocket 2.2). */
    private static final String REMOTE_ADDRESS = "jakarta.websocket.endpoint.remoteAddress";

    @Override
    public void onOpen(Session session, EndpointConfig config) {
        InetSocketAddress remote = (InetSocketAddress) session.getUserProperties().get(REMOTE_ADDRESS);
        try {
            session.getBasicRemote().sendText(remote.getAddress().getHostAddress() + "|" + session.isSecure()
                    + "|" + session.getRequestURI());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
