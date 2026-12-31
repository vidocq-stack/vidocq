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
package io.vidocq.transport.chappe.websocket;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.websocket.internal.ClientConnector;
import io.vidocq.transport.chappe.websocket.internal.ClientSettings;

/**
 * Opens WebSocket connections to a server (RFC 6455) and runs a {@link WebSocketHandler} on each, the interface a route
 * of a server runs.
 *
 * <pre>{@code
 * var client = WebSocketClient.builder(URI.create("wss://example.org/chat")).build();
 * WebSocket ws = client.connect(new WebSocketHandler() {
 *     @Override public void onText(WebSocket ws, String message) {
 *         System.out.println(message);
 *     }
 * });
 * ws.sendText("hello");
 * }</pre>
 *
 * Each {@link #connect} opens a connection of its own, over HTTP/1.1, and one virtual thread runs it. Virtual threads do
 * not keep a JVM alive: a {@code main} that returns ends its connections.
 * <p>
 * A {@code wss} URI always checks the certificate of the server and the host name it was issued for, and never goes out
 * in clear. A redirection or a request to authenticate is a refusal: the client follows none. The user info of the URI,
 * if any, is not sent: credentials go in a header.
 * <p>
 * Immutable, and safe from any thread.
 */
public final class WebSocketClient {

    /** How long a client waits for the TCP connection, the resolution of the host name included: 10 seconds. */
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);

    /** How long a client waits for the TLS handshake and the server's answer, both together: 10 seconds. */
    public static final Duration DEFAULT_HANDSHAKE_TIMEOUT = Duration.ofSeconds(10);

    private final ClientSettings settings;

    private WebSocketClient(ClientSettings settings) {
        this.settings = settings;
    }

    /**
     * A client of {@code uri}, whose scheme is {@code ws} or {@code wss}.
     *
     * @throws IllegalArgumentException if a client cannot connect to it: another scheme, no host, a fragment
     */
    public static Builder builder(URI uri) {
        ClientConnector.checkUri(uri);
        return new Builder(uri);
    }

    /**
     * Opens a connection and waits for the server to accept it. {@code handler} is then called from the thread of the
     * connection, {@link WebSocketHandler#onOpen onOpen} first: it may still run when this method returns.
     *
     * @return the open connection, which the handler gets too
     * @throws java.net.SocketTimeoutException if the server does not answer within the timeouts
     * @throws WebSocketRefusedException if the server answers with another status than {@code 101}
     * @throws IOException if the server cannot be reached, its certificate is not trusted, or it refuses the
     *     handshake. The message names the scheme, the host and the port, never the path nor the query. {@link
     *     WebSocketHandler#onHandshakeFailed} is told first, and the socket is closed
     */
    public WebSocket connect(WebSocketHandler handler) throws IOException {
        return ClientConnector.connect(settings, Objects.requireNonNull(handler, "handler"));
    }

    /** Builds a {@link WebSocketClient}. Not thread-safe. */
    public static final class Builder {
        private final URI uri;
        private final Headers.Builder headers = Headers.builder();
        private List<String> subprotocols = List.of();
        private SSLContext sslContext;
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration handshakeTimeout = DEFAULT_HANDSHAKE_TIMEOUT;
        private UnaryOperator<Headers> onRequest = UnaryOperator.identity();
        private BiConsumer<StatusCode, Headers> onResponse = (_, _) -> {};

        private Builder(URI uri) {
            this.uri = uri;
        }

        /**
         * Adds a header to the request of the handshake.
         *
         * @throws IllegalArgumentException if it is not a valid header, or is one Chappe writes itself ({@code Host},
         *     {@code Upgrade}, {@code Connection}, {@code Sec-WebSocket-Key}, {@code Sec-WebSocket-Version}, {@code
         *     Sec-WebSocket-Protocol}) or one that announces a body
         */
        public Builder header(String name, String value) {
            ClientConnector.checkHeader(name, value);
            headers.add(name, value);
            return this;
        }

        /**
         * The subprotocols asked for, the preferred one first; {@link WebSocket#subprotocol()} is the one the server
         * chose. Replaces the ones set before.
         *
         * @throws IllegalArgumentException if one is not a token, or comes twice
         */
        public Builder subprotocols(String... subprotocols) {
            var asked = List.of(subprotocols);
            ClientConnector.checkSubprotocols(asked);
            this.subprotocols = asked;
            return this;
        }

        /**
         * The certificates a {@code wss} URI trusts, and the client's own if it has one; by default, those of {@link
         * SSLContext#getDefault()}. Not used by a {@code ws} URI.
         */
        public Builder sslContext(SSLContext sslContext) {
            this.sslContext = Objects.requireNonNull(sslContext, "sslContext");
            return this;
        }

        /** Bounds the resolution of the host name and the TCP connection; {@link #DEFAULT_CONNECT_TIMEOUT} by default. */
        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = requirePositive("connectTimeout", connectTimeout);
            return this;
        }

        /**
         * Bounds the TLS handshake and the wait for the whole answer of the server, both together; {@link
         * #DEFAULT_HANDSHAKE_TIMEOUT} by default.
         */
        public Builder handshakeTimeout(Duration handshakeTimeout) {
            this.handshakeTimeout = requirePositive("handshakeTimeout", handshakeTimeout);
            return this;
        }

        /**
         * A function that sees every header of the request, before the connection is opened, and returns the ones to
         * send. Of the headers Chappe writes itself (see {@link #header}), it changes {@code Sec-WebSocket-Protocol}
         * alone: what it says of the others is ignored. {@link #connect} throws what it throws, or an {@link
         * IllegalArgumentException} when it returns a header that is not valid.
         */
        public Builder onRequest(UnaryOperator<Headers> onRequest) {
            this.onRequest = Objects.requireNonNull(onRequest, "onRequest");
            return this;
        }

        /**
         * Sees the status and the headers of the server's answer, a refusal included, before the client checks it.
         * {@link #connect} throws what it throws, and the connection is closed.
         */
        public Builder onResponse(BiConsumer<StatusCode, Headers> onResponse) {
            this.onResponse = Objects.requireNonNull(onResponse, "onResponse");
            return this;
        }

        public WebSocketClient build() {
            return new WebSocketClient(new ClientSettings(
                    uri,
                    headers.build(),
                    subprotocols,
                    sslContext,
                    connectTimeout,
                    handshakeTimeout,
                    onRequest,
                    onResponse));
        }

        private static Duration requirePositive(String what, Duration value) {
            Objects.requireNonNull(value, what);
            if (value.isZero() || value.isNegative()) {
                throw new IllegalArgumentException(what + " must be positive, not " + value);
            }
            return value;
        }
    }
}
