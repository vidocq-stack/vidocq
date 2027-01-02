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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.net.URI;
import java.util.Base64;
import java.util.Map;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Router;

import org.junit.jupiter.api.Test;

/**
 * The origin check of a native WebSocket route, run on the router without a server. The text of
 * the refusal WARNING is checked end to end by {@code WebSocketOriginTest} of {@code chappe-tests}.
 */
class WebSocketRouteOriginTest {

    private static final int FORBIDDEN = 403;

    private static int status(WebSocketOrigins origins, String origin, String host, boolean secure) throws Exception {
        Router router = Router.builder()
                .add(WebSocketRoutes.webSocket("/ws", new WebSocketHandler() {}, origins))
                .build();
        return router.handle(new Handshake(origin, host, secure)).status().code();
    }

    @Test
    void theServerOriginOnTheOtherSchemeIsRefused() throws Exception {
        var origins = WebSocketOrigins.sameOrigin().requireSameScheme("app.ws.same-scheme");

        assertEquals(FORBIDDEN, status(origins, "http://a:8443", "a:8443", true));
        assertEquals(FORBIDDEN, status(origins, "https://a:8080", "a:8080", false));
        assertNotEquals(FORBIDDEN, status(origins, "https://a:8443", "a:8443", true));
    }

    @Test
    void theServerOriginOnTheOtherSchemeIsRefusedByDefault() throws Exception {
        Router router = Router.builder()
                .add(WebSocketRoutes.webSocket("/ws", new WebSocketHandler() {}))
                .build();

        assertEquals(
                FORBIDDEN,
                router.handle(new Handshake("http://a:8443", "a:8443", true))
                        .status()
                        .code());
        assertNotEquals(
                FORBIDDEN,
                router.handle(new Handshake("https://a:8443", "a:8443", true))
                        .status()
                        .code());
        assertEquals(FORBIDDEN, status(WebSocketOrigins.parse("http://localhost:5173"), "http://a", "a", true));
    }

    @Test
    void hostAndPortOnlyAllowsTheServerOriginOnTheOtherScheme() throws Exception {
        var origins = WebSocketOrigins.sameOrigin().hostAndPortOnly();

        assertNotEquals(FORBIDDEN, status(origins, "http://a:8443", "a:8443", true));
        assertNotEquals(FORBIDDEN, status(origins, "https://a:8080", "a:8080", false));
        assertEquals(FORBIDDEN, status(origins, "https://evil.example", "a:8080", false));
    }

    @Test
    void anotherSiteIsRefusedWithOrWithoutTheSchemeCheck() throws Exception {
        assertEquals(
                FORBIDDEN,
                status(WebSocketOrigins.sameOrigin().requireSameScheme(), "https://evil.example", "a", true));
        assertEquals(FORBIDDEN, status(WebSocketOrigins.sameOrigin(), "https://evil.example", "a", true));
    }

    /** A WebSocket upgrade request with an {@code Origin} and a {@code Host}, on a secure connection or not. */
    private record Handshake(String origin, String host, boolean isSecure) implements Request {

        @Override
        public HttpMethod method() {
            return HttpMethod.GET;
        }

        @Override
        public URI uri() {
            return URI.create("http://" + host + "/ws");
        }

        @Override
        public String path() {
            return "/ws";
        }

        @Override
        public String query() {
            return null;
        }

        @Override
        public HttpVersion version() {
            return HttpVersion.HTTP_1_1;
        }

        @Override
        public Headers headers() {
            return Headers.builder()
                    .add("Host", host)
                    .add("Upgrade", "websocket")
                    .add("Connection", "Upgrade")
                    .add("Sec-WebSocket-Version", "13")
                    .add("Sec-WebSocket-Key", Base64.getEncoder().encodeToString(new byte[16]))
                    .add("Origin", origin)
                    .build();
        }

        @Override
        public Body body() {
            return Body.empty();
        }

        @Override
        public Map<String, String> pathParams() {
            return Map.of();
        }

        @Override
        public Map<String, String> queryParams() {
            return Map.of();
        }
    }
}
