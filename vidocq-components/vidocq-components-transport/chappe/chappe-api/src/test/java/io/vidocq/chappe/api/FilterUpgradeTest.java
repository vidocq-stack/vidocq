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
package io.vidocq.chappe.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.net.URI;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * A header filter keeps a {@link Takeover} a takeover, whatever its protocol (the first four cases use takeovers of
 * no protocol at all), and a connection upgrade an upgrade: the transport recognises a {@link WebSocketUpgrade} or a
 * {@link ConnectionUpgrade} by its type, so a filter that rebuilt it as a plain response made the transport answer
 * {@code 101} and go on reading HTTP on the connection. It keeps a {@link GrpcDispatch} or a {@link GrpcWebDispatch}
 * as it is for the same reason: rebuilt, the call was answered an empty {@code 200} and never dispatched.
 */
class FilterUpgradeTest {

    private static final Request REQUEST = new GetRequest();

    /** A takeover whose protocol writes a head, as an upgrade does: it keeps the headers it is given. */
    private record HeadTakeover(Headers headers, Object protocol) implements Takeover {
        @Override
        public StatusCode status() {
            return StatusCode.SWITCHING_PROTOCOLS;
        }

        @Override
        public Takeover withHeaders(Headers headers) {
            return new HeadTakeover(headers, protocol);
        }
    }

    /** A takeover whose protocol writes its own response, as a gRPC call does. */
    private record StreamTakeover() implements Takeover {
        @Override
        public StatusCode status() {
            return StatusCode.OK;
        }

        @Override
        public Headers headers() {
            return Headers.empty();
        }

        @Override
        public Takeover withHeaders(Headers headers) {
            return this;
        }
    }

    @Test
    void aHeaderFilterKeepsATakeoverThatWritesAHead() throws Exception {
        Object protocol = new Object();
        Handler next = request -> new HeadTakeover(Headers.of("X-Trace", "1"), protocol);

        Response response =
                Filter.addHeader("X-Frame-Options", "DENY").apply(next).handle(REQUEST);

        HeadTakeover takeover = assertInstanceOf(HeadTakeover.class, response);
        assertSame(protocol, takeover.protocol());
        assertEquals("1", takeover.headers().firstOrNull("X-Trace"));
        assertEquals("DENY", takeover.headers().firstOrNull("X-Frame-Options"));
    }

    @Test
    void aConditionalHeaderFilterKeepsATakeoverThatWritesAHead() throws Exception {
        Object protocol = new Object();
        Handler next = request -> new HeadTakeover(Headers.empty(), protocol);

        Response response = Filter.addHeaderIf(() -> true, "X-Frame-Options", "DENY")
                .apply(next)
                .handle(REQUEST);

        HeadTakeover takeover = assertInstanceOf(HeadTakeover.class, response);
        assertSame(protocol, takeover.protocol());
        assertEquals("DENY", takeover.headers().firstOrNull("X-Frame-Options"));
    }

    @Test
    void aHeaderFilterLeavesAStreamTakeoverAsItIs() throws Exception {
        StreamTakeover original = new StreamTakeover();

        Response response = Filter.addHeader("X-Frame-Options", "DENY")
                .apply(request -> original)
                .handle(REQUEST);

        assertSame(original, response);
    }

    @Test
    void gzipLeavesATakeoverAlone() throws Exception {
        HeadTakeover head = new HeadTakeover(Headers.of("Content-Type", "text/plain"), new Object());
        StreamTakeover stream = new StreamTakeover();
        Request gzipRequest = new GetRequest(Headers.of("Accept-Encoding", "gzip"));

        assertSame(head, Filter.gzip(0).apply(request -> head).handle(gzipRequest));
        assertSame(stream, Filter.gzip(0).apply(request -> stream).handle(gzipRequest));
    }

    @Test
    void aHeaderFilterKeepsAWebSocketUpgrade() throws Exception {
        WebSocketHandler handler = new WebSocketHandler() {};
        Handler next = request -> new WebSocketUpgrade(handler, "chat", request, Headers.of("X-Trace", "1"));

        Response response =
                Filter.addHeader("X-Frame-Options", "DENY").apply(next).handle(REQUEST);

        WebSocketUpgrade upgrade = assertInstanceOf(WebSocketUpgrade.class, response);
        assertSame(handler, upgrade.handler());
        assertEquals("chat", upgrade.subprotocol());
        assertSame(REQUEST, upgrade.handshakeRequest());
        assertEquals("1", upgrade.headers().firstOrNull("X-Trace"));
        assertEquals("DENY", upgrade.headers().firstOrNull("X-Frame-Options"));
    }

    @Test
    void aHeaderFilterKeepsAConnectionUpgrade() throws Exception {
        UpgradeHandler handler = connection -> {};
        Handler next = request -> new ConnectionUpgrade(
                StatusCode.SWITCHING_PROTOCOLS, upgradeHeaders().build(), handler);

        Response response =
                Filter.addHeader("X-Frame-Options", "DENY").apply(next).handle(REQUEST);

        ConnectionUpgrade upgrade = assertInstanceOf(ConnectionUpgrade.class, response);
        assertSame(handler, upgrade.handler());
        assertEquals(StatusCode.SWITCHING_PROTOCOLS, upgrade.status());
        assertEquals("custom", upgrade.headers().firstOrNull("Upgrade"));
        assertEquals("DENY", upgrade.headers().firstOrNull("X-Frame-Options"));
    }

    @Test
    void gzipLeavesAnUpgradeAlone() throws Exception {
        ConnectionUpgrade original = new ConnectionUpgrade(
                StatusCode.SWITCHING_PROTOCOLS,
                upgradeHeaders().add("Content-Type", "text/plain").build(),
                connection -> {});
        Request gzipRequest = new GetRequest(Headers.of("Accept-Encoding", "gzip"));

        Response response = Filter.gzip(0).apply(request -> original).handle(gzipRequest);

        assertSame(original, response);
        assertFalse(response.headers().contains("Content-Encoding"));
    }

    @Test
    void aHeaderFilterKeepsAGrpcDispatch() throws Exception {
        GrpcDispatch original = new GrpcDispatch(call -> {});

        Response response = Filter.addHeader("X-Frame-Options", "DENY")
                .apply(request -> original)
                .handle(REQUEST);

        assertSame(original, response);
    }

    @Test
    void aHeaderFilterKeepsAGrpcWebDispatch() throws Exception {
        GrpcWebDispatch original = new GrpcWebDispatch(call -> {}, GrpcWebDispatch.Mode.BINARY);

        Response response = Filter.addHeader("X-Frame-Options", "DENY")
                .apply(request -> original)
                .handle(REQUEST);

        assertSame(original, response);
    }

    @Test
    void gzipLeavesAGrpcDispatchAlone() throws Exception {
        GrpcDispatch original = new GrpcDispatch(call -> {});
        Request gzipRequest = new GetRequest(Headers.of("Accept-Encoding", "gzip"));

        Response response = Filter.gzip(0).apply(request -> original).handle(gzipRequest);

        assertSame(original, response);
    }

    private static Headers.Builder upgradeHeaders() {
        return Headers.builder().add("Upgrade", "custom").add("Connection", "Upgrade");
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
