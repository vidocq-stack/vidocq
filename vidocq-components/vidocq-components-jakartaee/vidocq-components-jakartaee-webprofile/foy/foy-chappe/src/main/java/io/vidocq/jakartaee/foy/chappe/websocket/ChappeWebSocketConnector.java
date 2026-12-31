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
package io.vidocq.jakartaee.foy.chappe.websocket;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.websocket.WebSocketClient;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketConnector;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketListener;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketRefusedException;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketUpgradeHandler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opens the connections of a client with Chappe's {@link WebSocketClient}. Its events go through a
 * {@link WebSocketTakeover}, as those of the server: the same order, the same close codes, and the same end when the
 * application stops.
 */
public final class ChappeWebSocketConnector implements WebSocketConnector {

    private static final String SUBPROTOCOL = "Sec-WebSocket-Protocol";

    /** {@code null} outside an application. */
    private final VidocqServletContext context;

    /** The connector of a JVM without a web application, found as a Java service. */
    public ChappeWebSocketConnector() {
        this(null);
    }

    /** The connector of the application of {@code context}, whose undeploy closes the connections. */
    public ChappeWebSocketConnector(VidocqServletContext context) {
        this.context = context;
    }

    @Override
    public void connect(Target target, Connection connection) throws IOException {
        if (context != null && !context.isInitializedInternal()) {
            throw new IllegalStateException("No WebSocket connection can be opened while the application deploys");
        }
        var upgrade = new ClientUpgrade(connection);
        var builder = WebSocketClient.builder(target.uri())
                .subprotocols(target.subprotocols().toArray(String[]::new))
                .connectTimeout(target.connectTimeout())
                .handshakeTimeout(target.handshakeTimeout())
                .onRequest(headers -> headersOf(target.onRequest().apply(mapOf(headers))))
                .onResponse((_, headers) -> {
                    upgrade.subprotocol.set(headers.firstOrNull(SUBPROTOCOL));
                    target.onResponse().accept(mapOf(headers));
                });
        if (target.sslContext() != null) {
            builder.sslContext(target.sslContext());
        }
        var client = builder.build();
        ClassLoader loader = context != null ? context.getClassLoader()
                : Thread.currentThread().getContextClassLoader();
        try {
            client.connect(new WebSocketTakeover(upgrade, context, loader));
        } catch (io.vidocq.transport.chappe.websocket.WebSocketRefusedException e) {
            throw new WebSocketRefusedException(e.status(), e);
        } catch (RuntimeException e) {
            // onRequest or onResponse failed, or the first returned a header that is not one.
            throw new IOException("The WebSocket handshake was given up: " + e.getClass().getName(), e);
        }
    }

    /** The headers by name ignoring case, in a map and lists the application may change. */
    private static Map<String, List<String>> mapOf(Headers headers) {
        var all = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        headers.forEach(entry -> all.computeIfAbsent(entry.name(), _ -> new ArrayList<>()).add(entry.value()));
        return all;
    }

    private static Headers headersOf(Map<String, List<String>> all) {
        var headers = Headers.builder();
        all.forEach((name, values) -> values.forEach(value -> headers.add(name, value)));
        return headers.build();
    }

    /** What the takeover asks of an upgraded request, for a connection this side opened. */
    private static final class ClientUpgrade implements WebSocketUpgradeHandler {
        private final Connection connection;
        /** What the server's answer says, which Chappe checked before it opens the connection. */
        private final AtomicReference<String> subprotocol = new AtomicReference<>();

        private ClientUpgrade(Connection connection) {
            this.connection = connection;
        }

        @Override
        public String subprotocol() {
            return subprotocol.get();
        }

        @Override
        public WebSocketListener listener() {
            return connection.opened(subprotocol());
        }

        @Override
        public void destroy() {
            connection.ended();
        }
    }
}
