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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.net.URI;
import java.util.Map;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Filter;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;

/**
 * A header filter keeps a WebSocket upgrade an upgrade, through {@code Takeover.withHeaders}: rebuilt as a plain
 * response, the transport answered {@code 101} and went on reading HTTP on the connection (BUG-20261213-11).
 */
class FilterKeepsWebSocketUpgradeTest {

    private static final Request REQUEST = new GetRequest();

    @Test
    void aHeaderFilterKeepsAWebSocketUpgrade() throws Exception {
        WebSocketHandler handler = new WebSocketHandler() {};
        Handler next = request -> WebSocketUpgrade.of(handler, "chat", request, Headers.of("X-Trace", "1"));

        Response response =
                Filter.addHeader("X-Frame-Options", "DENY").apply(next).handle(REQUEST);

        WebSocketUpgrade upgrade = assertInstanceOf(WebSocketUpgrade.class, response);
        assertSame(handler, upgrade.handler());
        assertEquals("chat", upgrade.subprotocol());
        assertSame(REQUEST, upgrade.handshakeRequest());
        assertEquals("1", upgrade.headers().firstOrNull("X-Trace"));
        assertEquals("DENY", upgrade.headers().firstOrNull("X-Frame-Options"));
    }

    /** A {@code GET /ws}. */
    private record GetRequest(Headers headers) implements Request {
        GetRequest() {
            this(Headers.empty());
        }

        @Override
        public HttpMethod method() {
            return HttpMethod.GET;
        }

        @Override
        public String path() {
            return "/ws";
        }

        @Override
        public URI uri() {
            return URI.create("http://localhost/ws");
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
