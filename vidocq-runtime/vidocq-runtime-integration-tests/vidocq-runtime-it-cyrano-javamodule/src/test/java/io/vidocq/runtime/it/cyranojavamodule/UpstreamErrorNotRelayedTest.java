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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.vidocq.runtime.core.VidocqBootstrap;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * A resource method that calls a service through a Rest Client, and lets the {@code WebApplicationException} of an
 * error answer through, answers its own caller with a bare 500: none of the headers or the body of the service it
 * called (Cassini answers a response it did not build by its status alone).
 */
class UpstreamErrorNotRelayedTest {

    private static final String HOST = "vidocq.chappe.listener.default.host";
    private static final String PORT = "vidocq.chappe.listener.default.port";
    private static final String SECRET_BODY = "java.lang.IllegalStateException at com.internal.Service.secret(Service.java:42)";

    @Test
    void theHeadersAndTheBodyOfTheFailedServiceDoNotReachTheCaller() throws Exception {
        HttpServer failing = HttpServer.create(
                new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), GreetingClient.PORT), 0);
        failing.createContext("/remote-failure", exchange -> {
            byte[] body = SECRET_BODY.getBytes(StandardCharsets.UTF_8);
            var headers = exchange.getResponseHeaders();
            headers.add("Content-Type", "text/plain");
            headers.add("Set-Cookie", "session=internal-secret; Path=/");
            headers.add("WWW-Authenticate", "Basic realm=\"internal\"");
            headers.add("X-Internal-Trace", "host-17.internal");
            exchange.sendResponseHeaders(500, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        failing.start();
        int port = freePort();
        System.setProperty(HOST, "127.0.0.1");
        System.setProperty(PORT, String.valueOf(port));
        VidocqBootstrap bootstrap = VidocqBootstrap.create().configure().start();
        try (HttpClient caller = HttpClient.newHttpClient()) {
            HttpResponse<String> answer = caller.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/failure-relay")).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(500, answer.statusCode());
            assertFalse(answer.body().contains("secret"), "the body of the failed service: " + answer.body());
            assertTrue(answer.body().isEmpty(), "a bare 500, got: " + answer.body());
            for (String name : new String[] {"Set-Cookie", "WWW-Authenticate", "X-Internal-Trace"}) {
                assertTrue(answer.headers().firstValue(name).isEmpty(),
                        name + " of the failed service reached the caller: " + answer.headers().map());
            }
        } finally {
            bootstrap.shutdown();
            failing.stop(0);
            System.clearProperty(HOST);
            System.clearProperty(PORT);
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.ofLiteral("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }
}
