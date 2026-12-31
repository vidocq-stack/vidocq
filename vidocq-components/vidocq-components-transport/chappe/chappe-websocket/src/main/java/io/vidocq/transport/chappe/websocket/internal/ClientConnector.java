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
package io.vidocq.transport.chappe.websocket.internal;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.api.internal.HeaderFields;
import io.vidocq.transport.chappe.http.ClientTransport;
import io.vidocq.transport.chappe.http.internal.SetupWatchdog;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;

/** Opens the connections of a {@code WebSocketClient}, and refuses the settings that cannot work. */
public final class ClientConnector {

    /** The bounds of the server's own connections: a write, a frame, and the wait for the end of the connection. */
    private static final Duration READ_TIMEOUT = ServerConfig.DEFAULT.readTimeout();

    private static final Duration WRITE_TIMEOUT = ServerConfig.DEFAULT.writeTimeout();

    private ClientConnector() {}

    /** @throws IllegalArgumentException if a client cannot connect to {@code uri} */
    public static void checkUri(URI uri) {
        ClientOrigin.of(uri);
    }

    /** @throws IllegalArgumentException if the header is not valid, or is one Chappe writes itself */
    public static void checkHeader(String name, String value) {
        HeaderFields.requireValid("header", name, value);
        String lowerCase = name.toLowerCase(Locale.ROOT);
        if (ClientHandshake.RESERVED.contains(lowerCase)) {
            throw new IllegalArgumentException("The header " + name + " of a WebSocket handshake is not settable");
        }
        if (lowerCase.equals("sec-websocket-protocol")) {
            throw new IllegalArgumentException("The subprotocols are set with subprotocols(), not with a header");
        }
    }

    /** @throws IllegalArgumentException if one is not a token, or comes twice (RFC 6455 §4.1) */
    public static void checkSubprotocols(List<String> subprotocols) {
        for (String subprotocol : subprotocols) {
            if (!HeaderFields.isToken(subprotocol)) {
                throw new IllegalArgumentException(
                        "Invalid WebSocket subprotocol: " + HeaderFields.printable(subprotocol) + " (must be a token)");
            }
        }
        if (subprotocols.stream().distinct().count() != subprotocols.size()) {
            throw new IllegalArgumentException("A WebSocket subprotocol is asked for twice");
        }
    }

    /**
     * Opens a connection and starts its thread, which calls {@code handler}. A failure closes the socket, and goes to
     * {@link WebSocketHandler#onHandshakeFailed} before it is thrown.
     */
    public static WebSocket connect(ClientSettings settings, WebSocketHandler handler) throws IOException {
        try {
            return open(settings, handler);
        } catch (IOException | RuntimeException e) {
            handshakeFailed(handler, e);
            throw e;
        }
    }

    private static void handshakeFailed(WebSocketHandler handler, Exception cause) {
        try {
            handler.onHandshakeFailed(cause);
        } catch (RuntimeException e) {
            // A handler may throw the very failure it was given, which cannot suppress itself.
            if (!e.equals(cause)) cause.addSuppressed(e);
        }
    }

    private static WebSocket open(ClientSettings settings, WebSocketHandler handler) throws IOException {
        // The application's hook and the TLS context first: what they refuse opens no socket.
        var handshake =
                ClientHandshake.of(settings.uri(), settings.headers(), settings.subprotocols(), settings.onRequest());
        var origin = handshake.origin();
        var sslContext = origin.secure() ? sslContext(settings) : null;

        var transport = ClientTransport.connect(
                origin.host(), origin.port(), settings.connectTimeout(), READ_TIMEOUT, WRITE_TIMEOUT);
        boolean opened = false;
        try {
            var readBuffer = ResponseHead.newBuffer();
            var answer = exchange(transport, handshake, sslContext, settings.handshakeTimeout(), readBuffer);
            settings.onResponse().accept(StatusCode.of(answer.status()), answer.headers());
            String subprotocol = handshake.accept(answer);

            var request =
                    ClientRequest.of(settings.uri(), handshake, transport.remoteAddress(), transport.localAddress());
            var connection = new WebSocketConnection(
                    new WebSocketChannels(
                            transport.readChannel(),
                            transport.writeChannel(),
                            transport::closeAfterServer,
                            readBuffer,
                            transport::abort,
                            WebSocketRole.CLIENT),
                    transport.boundedReadChannel("WebSocket message"),
                    READ_TIMEOUT,
                    handler,
                    request,
                    subprotocol,
                    transport::boundEnd);
            Thread.ofVirtual().name("chappe-ws-client").start(connection::run);
            opened = true;
            return connection;
        } finally {
            if (!opened) transport.abort();
        }
    }

    /** The context of a {@code wss} URI: it is never opened in clear, nor without checking the certificate. */
    private static SSLContext sslContext(ClientSettings settings) throws IOException {
        if (settings.sslContext() != null) return settings.sslContext();
        try {
            return SSLContext.getDefault();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("The JVM has no default TLS context for a wss URI", e);
        }
    }

    /** The TLS handshake, the request and the head of its answer, all within {@code timeout}. */
    private static ResponseHead exchange(
            ClientTransport transport,
            ClientHandshake handshake,
            SSLContext sslContext,
            Duration timeout,
            ByteBuffer readBuffer)
            throws IOException {
        var origin = handshake.origin();
        var setup = SetupWatchdog.start(transport::abort, timeout, "The WebSocket handshake with " + origin);
        try {
            if (sslContext != null) transport.secure(sslContext, origin.host(), origin.port(), "http/1.1");
            write(transport.writeChannel(), ByteBuffer.wrap(handshake.requestHead()));
            var answer = ResponseHead.read(readBuffer, transport.readChannel());
            setup.done();
            return answer;
        } catch (IOException | RuntimeException e) {
            setup.failed(e);
            throw e;
        }
    }

    private static void write(WritableByteChannel channel, ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) {
            channel.write(bytes);
        }
    }
}
