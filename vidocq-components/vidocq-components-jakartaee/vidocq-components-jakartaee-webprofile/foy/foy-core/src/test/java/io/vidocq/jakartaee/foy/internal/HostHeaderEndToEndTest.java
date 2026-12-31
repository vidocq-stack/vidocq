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
package io.vidocq.jakartaee.foy.internal;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.internal.bridge.ChappeServletBridge;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.dispatcher.FilterRegistry;
import io.vidocq.jakartaee.foy.internal.dispatcher.ServletDispatcher;
import io.vidocq.jakartaee.foy.internal.dispatcher.UrlPatternMatcher;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Foy builds {@code getServerName()}, {@code getRequestURL()} and the {@code Location} of a redirect from the
 * {@code Host} header. A {@code Host} that is not {@code host[:port]} is refused by Chappe with 400 before any
 * servlet runs, so none of them can carry a path, a query or a fragment of the client's (BUG-20261205-86).
 */
class HostHeaderEndToEndTest {

    private final AtomicInteger calls = new AtomicInteger();
    private Server server;
    private int port;

    @BeforeEach
    void setUp() {
        HttpServlet servlet = new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                calls.incrementAndGet();
                if (req.getParameter("redirect") != null) {
                    resp.sendRedirect("next");
                    return;
                }
                resp.getWriter().write(req.getServerName() + "|" + req.getRequestURL());
            }
        };
        var ctx = new VidocqServletContext("/");
        var bridge = new ChappeServletBridge(
                new ServletDispatcher(List.of(new ServletDispatcher.Mapping(UrlPatternMatcher.of("/admin/*"), servlet,
                        "S"))),
                new FilterRegistry(List.of()), TestSecurity.permitAll(ctx), null, "/");
        var r = TestServerLauncher.start(bridge);
        server = r.server;
        port = r.port;
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @ParameterizedTest
    @ValueSource(strings = {"evil.example/public?", "evil.example#", "user@evil.example", "evil.example:80/x?"})
    void aHostThatIsNotAnAuthorityNeverReachesTheServlet(String host) throws IOException {
        String response = exchange("GET /admin/secret?redirect=1 HTTP/1.1\r\nHost: " + host
                + "\r\nConnection: close\r\n\r\n");
        assertTrue(response.startsWith("HTTP/1.1 400 "), response);
        assertEquals(0, calls.get(), "the servlet must not run");
    }

    @Test
    void anIpLiteralHostBuildsTheRequestUrlAndTheRedirect() throws IOException {
        String response = exchange("GET /admin/secret HTTP/1.1\r\nHost: [::1]:8443\r\nConnection: close\r\n\r\n");
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertTrue(response.endsWith("[::1]|http://[::1]:8443/admin/secret"), response);

        String redirect = exchange("""
                GET /admin/secret?redirect=1 HTTP/1.1\r
                Host: [::1]:8443\r
                Connection: close\r
                \r
                """);
        assertTrue(redirect.toLowerCase(java.util.Locale.ROOT).contains("\r\nlocation: http://[::1]:8443/admin/next\r\n"),
                redirect);
    }

    /**
     * An absolute-form target names the path and the server of the request (RFC 9112 §3.2.2): the servlet mapped on
     * its path runs, and {@code getServerName()}, {@code getRequestURL()} and a redirect name its authority. Chappe
     * gave Foy the whole URI as the path, which no servlet mapping but the default one matched (BUG-20261209-119).
     * An HTTP/1.0 request without {@code Host} gets the authority of the target as its {@code Host}.
     */
    @Test
    void anAbsoluteFormTargetNamesThePathAndTheServer() throws IOException {
        String response = exchange("""
                GET http://h.example:8080/admin/secret?q=1 HTTP/1.1\r
                Host: h.example:8080\r
                Connection: close\r
                \r
                """);
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertTrue(response.endsWith("h.example|http://h.example:8080/admin/secret"), response);
        assertEquals(1, calls.get());

        String redirect = exchange("""
                GET http://h.example:8080/admin/secret?redirect=1 HTTP/1.1\r
                Host: h.example:8080\r
                Connection: close\r
                \r
                """);
        assertTrue(redirect.toLowerCase(java.util.Locale.ROOT)
                .contains("\r\nlocation: http://h.example:8080/admin/next\r\n"), redirect);

        String http10 = exchange("GET http://h.example:8080/admin/secret HTTP/1.0\r\n\r\n");
        assertTrue(http10.endsWith("h.example|http://h.example:8080/admin/secret"), http10);
    }

    /**
     * A {@code Host} that names another server than the absolute-form target is refused before any servlet runs:
     * {@code getServerName()} can never name a host the target does not (BUG-20261209-119).
     */
    @Test
    void anAbsoluteFormTargetWithAnotherHostNeverReachesTheServlet() throws IOException {
        String response = exchange("""
                GET http://h.example:8080/admin/secret HTTP/1.1\r
                Host: other.example\r
                Connection: close\r
                \r
                """);
        assertTrue(response.startsWith("HTTP/1.1 400 "), response);
        assertEquals(0, calls.get(), "the servlet must not run");
    }

    /** Sends {@code request} whole, then reads the response up to the server's close. */
    private String exchange(String request) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
