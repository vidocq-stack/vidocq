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

import java.util.Objects;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Takeover;
import io.vidocq.transport.chappe.websocket.internal.Upgrade;

/**
 * The response that upgrades a connection to WebSocket (RFC 6455 section 1.3): the transport writes the {@code 101
 * Switching Protocols} of the handshake, then runs the session for {@link #handler()}.
 * <p>
 * The routes of {@link WebSocketRoutes} answer one once they checked the handshake and its origin. Answer one
 * yourself only after the same checks, as a container that runs its own WebSocket API on Chappe does. Its
 * {@linkplain #headers() headers} (a session cookie, a header an application sets during the handshake) are written on
 * the {@code 101} after the ones Chappe sets itself; a header Chappe writes itself, or that frames the message, is
 * dropped from them.
 */
public sealed interface WebSocketUpgrade extends Takeover permits Upgrade {

    /**
     * The upgrade to a session for {@code handler}.
     *
     * @param handler          the handler of the session
     * @param subprotocol      the subprotocol accepted ({@code Sec-WebSocket-Protocol}), or {@code null}
     * @param handshakeRequest the request as the route matched it, path parameters included, handed to
     *                         {@link WebSocketHandler#onOpen}; {@code null} for the request as it came
     * @param headers          extra headers for the {@code 101}; validated, and the ones Chappe writes itself dropped
     * @throws IllegalArgumentException if a header name or value is invalid, or the subprotocol is not a token
     */
    static WebSocketUpgrade of(
            WebSocketHandler handler, String subprotocol, Request handshakeRequest, Headers headers) {
        return new Upgrade(handler, subprotocol, handshakeRequest, Objects.requireNonNull(headers, "headers"));
    }

    /** {@link #of(WebSocketHandler, String, Request, Headers)} without extra headers. */
    static WebSocketUpgrade of(WebSocketHandler handler, String subprotocol, Request handshakeRequest) {
        return of(handler, subprotocol, handshakeRequest, Headers.empty());
    }

    /** {@link #of(WebSocketHandler, String, Request, Headers)} without request or extra headers. */
    static WebSocketUpgrade of(WebSocketHandler handler, String subprotocol) {
        return of(handler, subprotocol, null, Headers.empty());
    }

    /** {@link #of(WebSocketHandler, String, Request, Headers)} without subprotocol, request or extra headers. */
    static WebSocketUpgrade of(WebSocketHandler handler) {
        return of(handler, null, null, Headers.empty());
    }

    /** The handler of the session, once the handshake is confirmed. */
    WebSocketHandler handler();

    /** The subprotocol accepted, sent in {@code Sec-WebSocket-Protocol}, or {@code null}. */
    String subprotocol();

    /**
     * The handshake request as the route matched it, path parameters included, handed to
     * {@link WebSocketHandler#onOpen}; {@code null} when the upgrade was built without it (the transport then hands
     * the request as it came, which carries no path parameters).
     */
    Request handshakeRequest();

    /** This upgrade with {@code headers} on its {@code 101}, but for those Chappe writes itself. */
    @Override
    WebSocketUpgrade withHeaders(Headers headers);
}
