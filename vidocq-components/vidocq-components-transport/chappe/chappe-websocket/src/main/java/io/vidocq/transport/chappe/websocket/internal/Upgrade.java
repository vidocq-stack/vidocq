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
import java.util.Objects;
import java.util.Set;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.api.internal.HeaderFields;
import io.vidocq.transport.chappe.http.takeover.Http1Handover;
import io.vidocq.transport.chappe.http.takeover.Http1Takeover;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.transport.chappe.websocket.WebSocketUpgrade;

/**
 * The {@link WebSocketUpgrade} the transport runs: a connection that must be upgraded
 * to WebSocket (RFC 6455 §1.3) after sending the {@code 101 Switching Protocols} response.
 * <p>
 * Built by the routes of {@code WebSocketRoutes} and run
 * by {@code chappe-http} through its takeover interface. A normal application does not need
 * to instantiate it directly.
 * <p>
 * The optional {@link #headers() headers} (a session cookie, a header an application sets during
 * the handshake) are written on the {@code 101} after the ones Chappe sets itself. A header Chappe
 * writes itself, or that frames the message, is dropped from them.
 */
public final class Upgrade implements WebSocketUpgrade, Http1Takeover {

    private final WebSocketHandler handler;
    private final String subprotocol;
    private final Request handshakeRequest;
    private final Headers headers;

    /** The headers Chappe writes itself on the {@code 101}, or that cannot frame a message that has no body. */
    private static final Set<String> DROPPED_HEADERS = Set.of(
            "upgrade",
            "connection",
            "server",
            "x-chappe-build",
            "sec-websocket-accept",
            "sec-websocket-protocol",
            "sec-websocket-extensions",
            "content-length",
            "transfer-encoding");

    /**
     * @param headers extra headers for the {@code 101}; validated, and the ones Chappe writes itself are dropped
     * @throws IllegalArgumentException if a header name or value is invalid, or the subprotocol is not a token
     */
    public Upgrade(WebSocketHandler handler, String subprotocol, Request handshakeRequest, Headers headers) {
        this.handler = Objects.requireNonNull(handler, "handler");
        // Written as the Sec-WebSocket-Protocol header: an RFC 6455 §4.3 token (CHAPPE-008).
        if (subprotocol != null && !subprotocol.isEmpty() && !HeaderFields.isToken(subprotocol)) {
            throw new IllegalArgumentException(
                    "Invalid WebSocket subprotocol: " + HeaderFields.printable(subprotocol) + " (must be a token)");
        }
        this.subprotocol = subprotocol;
        this.handshakeRequest = handshakeRequest;
        this.headers =
                HeaderFields.validatedUpgradeHeaders(Objects.requireNonNull(headers, "headers"), DROPPED_HEADERS);
    }

    public Upgrade(WebSocketHandler handler, String subprotocol, Request handshakeRequest) {
        this(handler, subprotocol, handshakeRequest, Headers.empty());
    }

    public Upgrade(WebSocketHandler handler, String subprotocol) {
        this(handler, subprotocol, null);
    }

    public Upgrade(WebSocketHandler handler) {
        this(handler, null, null);
    }

    /** Handler to invoke once the handshake is confirmed. */
    @Override
    public WebSocketHandler handler() {
        return handler;
    }

    /**
     * The matched handshake {@link Request} — including route {@code pathParams()} — to hand to
     * {@link WebSocketHandler#onOpen}. Null when the upgrade was built without routing context
     * (then the transport falls back to the raw request, which carries no path parameters).
     */
    @Override
    public Request handshakeRequest() {
        return handshakeRequest;
    }

    /** Accepted subprotocol (sent in {@code Sec-WebSocket-Protocol}), or {@code null}. */
    @Override
    public String subprotocol() {
        return subprotocol;
    }

    @Override
    public StatusCode status() {
        return StatusCode.of(101);
    }

    @Override
    public Headers headers() {
        return headers;
    }

    @Override
    public Upgrade withHeaders(Headers headers) {
        return new Upgrade(handler, subprotocol, handshakeRequest, headers);
    }

    /** Tells the handler, whose own failure must not hide the one of the handshake. */
    private void handshakeFailed(Exception cause) {
        try {
            handler.onHandshakeFailed(cause);
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
        }
    }

    /**
     * Writes the {@code 101} and runs the session on the connection's thread (RFC 6455). Every write, the {@code 101}
     * included, is bounded by {@code writeTimeout} (CHAPPE-055); each read inside a frame, once its first byte
     * arrived, by {@code readTimeout} (BUG-20261203-20); after this side's Close frame the peer has {@code readTimeout}
     * to answer with its own (CHAPPE-056).
     */
    @Override
    public void takeOver(Http1Handover connection) throws IOException {
        var request = connection.request();
        try {
            WebSocketHandshake.writeResponse(
                    connection.writeChannel(),
                    request.headers().firstOrNull("Sec-WebSocket-Key"),
                    subprotocol,
                    headers,
                    connection.config().exposeBuildInfo());
        } catch (IOException | RuntimeException e) {
            handshakeFailed(e);
            throw e;
        }
        // Prefer the matched handshake request (carries route pathParams) over the raw one.
        var handshake = handshakeRequest != null ? handshakeRequest : request;
        new WebSocketConnection(
                        new WebSocketChannels(
                                connection.readChannel(),
                                connection.writeChannel(),
                                connection.closeable(),
                                connection.readBuffer(),
                                connection.abortCloseable()),
                        connection.boundedReadChannel("WebSocket message"),
                        connection.config().readTimeout(),
                        handler,
                        handshake,
                        subprotocol,
                        connection::boundNextRead)
                .run();
    }
}
