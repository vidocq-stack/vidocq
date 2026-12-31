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
package io.vidocq.jakartaee.foy.spi.websocket;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import javax.net.ssl.SSLContext;

/**
 * Opens the WebSocket connections of a client: the transport's side of {@code WebSocketContainer.connectToServer}.
 *
 * <p>Foy publishes the one of a web application as the {@code ServletContext} attribute {@link #ATTRIBUTE}: the
 * undeploy closes its connections as it does those of the server. Outside an application, it is a Java service
 * ({@link java.util.ServiceLoader}).
 */
public interface WebSocketConnector {

    /** Name of the {@code ServletContext} attribute holding the connector. */
    String ATTRIBUTE = "io.vidocq.jakartaee.foy.spi.websocket.WebSocketConnector";

    /**
     * What to connect to, and how.
     *
     * @param uri              the {@code ws} or {@code wss} URI
     * @param subprotocols     the subprotocols asked for, the preferred one first
     * @param sslContext       what a {@code wss} connection trusts, {@code null} for the default of the JVM
     * @param connectTimeout   bounds the resolution of the host name and the TCP connection
     * @param handshakeTimeout bounds the TLS handshake and the server's answer, both together
     * @param onRequest        sees the headers of the request, by name ignoring case, and returns the ones to send
     * @param onResponse       sees the headers of the server's complete answer, a refusal included
     */
    record Target(URI uri, List<String> subprotocols, SSLContext sslContext, Duration connectTimeout,
                  Duration handshakeTimeout, UnaryOperator<Map<String, List<String>>> onRequest,
                  Consumer<Map<String, List<String>>> onResponse) {

        /** Copies the list. */
        public Target {
            subprotocols = List.copyOf(subprotocols);
        }
    }

    /** The application's side of one connection. */
    interface Connection {

        /**
         * The server accepted the connection.
         *
         * @param subprotocol the subprotocol it chose, {@code null} for none
         * @return the listener of the connection's events, called next
         */
        WebSocketListener opened(String subprotocol);

        /**
         * The end of the connection, called once: after the listener's {@code onClose}, or alone when the connection
         * never opened.
         */
        void ended();
    }

    /**
     * Connects to {@code target}, and returns once the server accepted the connection. The events then come as
     * {@link WebSocketListener} says, on a thread of the connection: {@code onOpen} may still run.
     *
     * @throws IllegalArgumentException when a client cannot connect to {@code target}: another scheme, no host, a
     *                                  fragment, a subprotocol that is not a token
     * @throws IllegalStateException    when the application is still deploying
     * @throws WebSocketRefusedException when the server answers with another status than {@code 101}
     * @throws IOException              when the server cannot be reached, or its answer does not open a WebSocket
     */
    void connect(Target target, Connection connection) throws IOException;
}
