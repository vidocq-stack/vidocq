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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A malformed percent escape, over HTTP/1.1 and HTTP/2 alike. In the query string it is kept as it is, where
 * {@code queryParams()} threw and the handler was answered 500. In the path, the router matches each pattern on the
 * path as it came and decodes the captured segments once the whole pattern matched: a later route, or the 404, gets a
 * request that an earlier pattern does not match, where the decode of its capture answered 400 first.
 */
@Timeout(60)
class MalformedEscapeRoutingTest {

    private final AtomicInteger editCalls = new AtomicInteger();
    private Server server;

    @BeforeEach
    void setUp() {
        var router = Router.builder()
                .get("/search", req -> Response.ok("q=" + req.queryParams().get("q")))
                .get("/{a}/edit/{b}", _ -> {
                    editCalls.incrementAndGet();
                    return Response.ok("edit");
                })
                .get(
                        "/legacy%zz/view/{b}",
                        req -> Response.ok("view:" + req.pathParams().get("b")))
                .notFound(_ -> Response.builder()
                        .status(StatusCode.NOT_FOUND)
                        .body("none")
                        .build())
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void aMalformedEscapeInTheQueryIsKeptOverHttp1() throws IOException {
        assertEquals("200 q=%zz a", http1("/search?q=%zz+a"));
    }

    @Test
    void aMalformedEscapeInTheQueryIsKeptOverHttp2() throws IOException {
        assertEquals("200 q=%4", http2("/search?q=%4"));
    }

    @Test
    void theRouterReachesALaterRouteOrThe404OverHttp1() throws IOException {
        assertEquals("200 view:1", http1("/legacy%zz/view/1"));
        assertEquals("404 none", http1("/%zz/view/1"));
        assertEquals(400, Integer.parseInt(http1("/%zz/edit/1").substring(0, 3)));
        assertEquals(0, editCalls.get());
    }

    @Test
    void theRouterReachesALaterRouteOrThe404OverHttp2() throws IOException {
        assertEquals("200 view:1", http2("/legacy%zz/view/1"));
        assertEquals("404 none", http2("/%zz/view/1"));
        assertEquals(400, Integer.parseInt(http2("/%zz/edit/1").substring(0, 3)));
        assertEquals(0, editCalls.get());
    }

    /** The status code and the body of a {@code GET} of {@code target}, separated by a space. */
    private String http1(String target) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream()
                    .write(("GET " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String raw = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            int space = raw.indexOf(' ');
            return raw.substring(space + 1, space + 4) + " " + raw.substring(raw.indexOf("\r\n\r\n") + 4);
        }
    }

    private String http2(String target) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, H2TestConnection.requestHeaders("GET", target));
            h2.flush();
            var reply = h2.reply(1);
            return reply.status() + " " + reply.body();
        }
    }
}
