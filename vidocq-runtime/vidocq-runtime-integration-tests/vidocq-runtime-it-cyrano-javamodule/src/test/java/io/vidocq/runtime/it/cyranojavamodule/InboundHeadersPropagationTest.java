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
package io.vidocq.runtime.it.cyranojavamodule;

import com.sun.net.httpserver.HttpServer;
import io.vidocq.runtime.core.VidocqBootstrap;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * BUG-20261205-57: a client called while a Jakarta REST request is served, on the module path. The headers of that
 * request reach the {@code ClientHeadersFactory}, here the default one of {@code @RegisterClientHeaders}, which
 * propagates those the configuration names.
 */
class InboundHeadersPropagationTest {

    private static final String TRACE = "X-Trace";
    private static final String PROPAGATE = "org.eclipse.microprofile.rest.client.propagateHeaders";
    private static final String HOST = "vidocq.chappe.listener.default.host";
    private static final String PORT = "vidocq.chappe.listener.default.port";

    @Test
    void theClientPropagatesTheHeadersOfTheRequestBeingServed() throws Exception {
        HttpServer traced = HttpServer.create(
                new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), GreetingClient.PORT), 0);
        traced.createContext("/trace", exchange -> {
            byte[] body = ("trace=" + exchange.getRequestHeaders().getFirst(TRACE)
                    + " other=" + exchange.getRequestHeaders().getFirst("X-Other")).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        traced.start();
        int port = freePort();
        System.setProperty(HOST, "127.0.0.1");
        System.setProperty(PORT, String.valueOf(port));
        System.setProperty(PROPAGATE, TRACE);
        VidocqBootstrap bootstrap = VidocqBootstrap.create().configure().start();
        try (HttpClient caller = HttpClient.newHttpClient()) {
            assertEquals("trace=t1 other=null", relay(caller, port, "t1"));
            assertEquals("trace=t2 other=null", relay(caller, port, "t2"));
        } finally {
            bootstrap.shutdown();
            traced.stop(0);
            System.clearProperty(HOST);
            System.clearProperty(PORT);
            System.clearProperty(PROPAGATE);
        }
    }

    private static String relay(HttpClient caller, int port, String trace) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/relay"))
                .header(TRACE, trace).header("X-Other", "not propagated").build();
        return caller.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.ofLiteral("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }
}
