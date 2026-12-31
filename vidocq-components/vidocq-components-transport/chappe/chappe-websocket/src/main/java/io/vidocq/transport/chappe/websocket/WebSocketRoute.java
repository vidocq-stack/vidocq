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

import java.util.Base64;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.websocket.internal.WebSocketRefusalLog;

/**
 * The handler of a WebSocket route: checks the handshake (RFC 6455 §4.2.1) and its
 * origin, then upgrades. The routes of {@code WebSocketRoutes} bind it to their origin policy.
 */
record WebSocketRoute(WebSocketHandler handler, WebSocketOrigins origins) implements Handler {

    private static final System.Logger LOG = System.getLogger(WebSocketRoute.class.getName());

    /** The length of the nonce a {@code Sec-WebSocket-Key} encodes in base64. */
    private static final int KEY_BYTES = 16;

    @Override
    public Response handle(Request request) {
        if (request.version() != HttpVersion.HTTP_1_1) {
            return badRequest("WebSocket requires HTTP/1.1");
        }
        var headers = request.headers();
        if (!hasTokenIgnoreCase(headers.firstOrNull("Connection"), "upgrade")
                || !"websocket".equalsIgnoreCase(headers.firstOrNull("Upgrade"))) {
            return badRequest("Missing Upgrade: websocket / Connection: Upgrade");
        }
        if (!"13".equals(headers.firstOrNull("Sec-WebSocket-Version"))) {
            return Response.builder()
                    .status(StatusCode.of(426, "Upgrade Required"))
                    .header("Sec-WebSocket-Version", "13")
                    .build();
        }
        var key = headers.firstOrNull("Sec-WebSocket-Key");
        if (key == null || key.isBlank()) {
            return badRequest("Missing Sec-WebSocket-Key");
        }
        if (!isNonce(key)) {
            return badRequest("Sec-WebSocket-Key must be the base64 encoding of 16 bytes");
        }
        var origin = headers.firstOrNull("Origin");
        var host = headers.firstOrNull("Host");
        if (!origins.allows(origin, host, request.isSecure())) {
            WebSocketRefusalLog.refused(
                    LOG,
                    origin,
                    request.path(),
                    origins.setting(),
                    origins.refusesOnlyForTheScheme(origin, host, request.isSecure())
                            ? ". The origin is the server host and port on another scheme than the connection"
                                    + " (https on TLS); " + origins.schemeSwitch() + " compares host and port only"
                            : "");
            return Response.builder()
                    .status(StatusCode.FORBIDDEN)
                    .body("WebSocket origin not allowed")
                    .build();
        }
        // Carry the matched request (with route pathParams) so onOpen sees {param} captures.
        return WebSocketUpgrade.of(handler, null, request);
    }

    private static boolean isNonce(String key) {
        try {
            return Base64.getDecoder().decode(key).length == KEY_BYTES;
        } catch (IllegalArgumentException _) {
            return false; // not base64
        }
    }

    private static Response badRequest(String reason) {
        return Response.builder().status(StatusCode.BAD_REQUEST).body(reason).build();
    }

    private static boolean hasTokenIgnoreCase(String headerValue, String token) {
        if (headerValue == null) return false;
        int start = 0;
        int len = headerValue.length();
        while (start < len) {
            int comma = headerValue.indexOf(',', start);
            if (comma < 0) comma = len;
            int s = start;
            int e = comma;
            while (s < e && Character.isWhitespace(headerValue.charAt(s))) s++;
            while (e > s && Character.isWhitespace(headerValue.charAt(e - 1))) e--;
            if (e - s == token.length() && headerValue.regionMatches(true, s, token, 0, token.length())) {
                return true;
            }
            start = comma + 1;
        }
        return false;
    }
}
