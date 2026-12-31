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

import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Routes;

/**
 * The WebSocket routes (RFC 6455) a {@link Router} adds:
 * <pre>{@code
 * var origins = WebSocketOrigins.parse("https://app.example.com");
 * Router.builder()
 *     .add(WebSocketRoutes.webSocket("/chat/{room}", chat, origins))
 *     .build();
 * }</pre>
 * On an HTTP/1.1 {@code GET} request with the handshake headers, from an origin the policy allows, the connection is
 * upgraded and the handler receives the session events. Otherwise the handshake is refused:
 * <ul>
 *   <li>{@code 400 Bad Request} when it is malformed: not HTTP/1.1, no {@code Upgrade: websocket}, no {@code upgrade}
 *       token in {@code Connection}, or a {@code Sec-WebSocket-Key} that does not decode to 16 bytes (RFC 6455
 *       section 4.2.1);</li>
 *   <li>{@code 426 Upgrade Required} with {@code Sec-WebSocket-Version: 13} for another version;</li>
 *   <li>{@code 403 Forbidden} for an origin the policy refuses, logged at {@code WARNING}.</li>
 * </ul>
 * The route is a {@code GET} route of the builder it is added to: its filters apply, a filter that adds a header puts
 * it on the {@code 101}, and {@code Router.Builder#build()} refuses another {@code GET} route of the same pattern.
 */
public final class WebSocketRoutes {

    private WebSocketRoutes() {}

    /**
     * A WebSocket route that accepts the handshakes of the server's own origin only, against cross-site WebSocket
     * hijacking: {@link WebSocketOrigins#sameOrigin()}.
     */
    public static Routes webSocket(String pattern, WebSocketHandler handler) {
        return webSocket(pattern, handler, WebSocketOrigins.sameOrigin());
    }

    /**
     * A WebSocket route that accepts the handshakes {@code origins} allows. {@link WebSocketOrigins#read} reads the
     * policy of the settings, {@code websocket.allowed-origins} and {@code websocket.require-same-scheme}.
     */
    public static Routes webSocket(String pattern, WebSocketHandler handler, WebSocketOrigins origins) {
        Objects.requireNonNull(pattern, "pattern");
        var route = new WebSocketRoute(
                Objects.requireNonNull(handler, "handler"), Objects.requireNonNull(origins, "origins"));
        return router -> router.route(HttpMethod.GET, pattern, route);
    }
}
