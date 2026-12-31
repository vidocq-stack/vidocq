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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * An absolute-form request target ({@code GET http://x/public?/admin}) names the path and the authority of the
 * request (RFC 9112 §3.2.2): the router matches the path of the target, and a {@code Host} field that names another
 * authority is refused, so the {@code Host} a handler reads names the authority of {@code uri()}. {@code path()} used to
 * be the whole URI ({@code http://x/public}), which only a catch-all route matched while a filter reading {@code uri()}
 * saw {@code /public}, and the {@code Host} field could name another host, from which Foy builds
 * {@code getServerName()} (BUG-20261209-119).
 */
class AbsoluteFormTargetTest {

    private Server server;

    @BeforeEach
    void setUp() {
        var router = Router.builder()
                .get("/", request -> Response.ok(describe("root", request)))
                .get("/public", request -> Response.ok(describe("public", request)))
                .get("/admin/secret", request -> Response.ok(describe("admin", request)))
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    /** The route, then {@code path()}, {@code query()}, the {@code Host} field and the authority and path of the URI. */
    private static String describe(String route, Request request) {
        return route + "|" + request.path() + "|" + request.query() + "|"
                + request.headers().firstOrNull("Host") + "|" + request.uri().getRawAuthority() + "|"
                + request.uri().getRawPath();
    }

    /**
     * A {@code Host} that names the authority of the target, its host in any case and its port written or left to the
     * default of the scheme, is served; an HTTP/1.0 request without {@code Host} gets the authority of the target as
     * its {@code Host}.
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = ';',
            value = {
                "GET http://x/public?/admin HTTP/1.1\\r\\nHost: x; public|/public|/admin|x|x|/public",
                "GET http://h.example:8080/admin/secret?q=1 HTTP/1.1\\r\\nHost: H.Example:8080;"
                        + " admin|/admin/secret|q=1|H.Example:8080|h.example:8080|/admin/secret",
                "GET HTTPS://h.example/admin/secret HTTP/1.0;"
                        + " admin|/admin/secret|null|h.example|h.example|/admin/secret",
                "GET https://h.example/admin/secret HTTP/1.1\\r\\nHost: h.example:443;"
                        + " admin|/admin/secret|null|h.example:443|h.example|/admin/secret",
                "GET http://h.example:80/public HTTP/1.1\\r\\nHost: h.example; public|/public|null|h.example|h.example:80|/public",
                "GET http://h.example:/public HTTP/1.1\\r\\nHost: h.example; public|/public|null|h.example|h.example:|/public",
                "GET http://[::1]:8080/public HTTP/1.1\\r\\nHost: [::1]:8080;"
                        + " public|/public|null|[::1]:8080|[::1]:8080|/public",
                "GET http://h.example?q HTTP/1.1\\r\\nHost: h.example:; root|/|q|h.example:|h.example|/",
                "GET /public?q HTTP/1.1\\r\\nHost: other.example;"
                        + " public|/public|q|other.example|other.example|/public"
            })
    void theRouterMatchesThePathOfTheTargetAndTheHostIsItsAuthority(String head, String expected) throws IOException {
        String response = exchange(head.replace("\\r\\n", "\r\n") + "\r\nConnection: close\r\n\r\n");
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertTrue(response.endsWith("\r\n\r\n" + expected), response);
    }

    /**
     * A {@code Host} that names another authority than the target is refused, as Tomcat does by default: RFC 9112
     * §3.2.2 lets the server ignore it, but a front proxy that routes on {@code Host} would then disagree with the
     * server on the host of the request. So is an absolute-form with an empty host.
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = ';',
            value = {
                "GET http://x/public HTTP/1.1\\r\\nHost: other.example",
                "GET http://h.example/public HTTP/1.1\\r\\nHost: h.example:8080",
                "GET http://h.example/public HTTP/1.1\\r\\nHost: h.example:443",
                "GET https://h.example/public HTTP/1.1\\r\\nHost: h.example:80",
                "GET http://h.example:8080/public HTTP/1.1\\r\\nHost: h.example",
                "GET http://h.example/public HTTP/1.1\\r\\nHost: ",
                "GET http://h.example/public HTTP/1.0\\r\\nHost: other.example",
                "GET http://:80/public HTTP/1.1\\r\\nHost: h.example",
                "GET http://:/public HTTP/1.0"
            })
    void aHostThatIsNotTheAuthorityOfTheTargetIsRefused(String head) throws IOException {
        String response = exchange(head.replace("\\r\\n", "\r\n") + "\r\nConnection: close\r\n\r\n");
        assertTrue(response.startsWith("HTTP/1.1 400 "), response);
    }

    /** Sends {@code request} whole, then reads the response up to the server's close. */
    private String exchange(String request) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
