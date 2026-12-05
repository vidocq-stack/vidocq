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
package io.vidocq.chappe.tests;

import static io.vidocq.chappe.tests.H2TestConnection.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.chappe.api.Request;
import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A {@code Host} field, or an HTTP/2 {@code :authority}, that is not {@code uri-host [":" port]} gets 400 and never
 * reaches the handler (RFC 9110 §7.2, RFC 9112 §3.2, RFC 9113 §8.3.1). The server builds {@code uri()} from it: a
 * {@code /}, {@code ?} or {@code #} in it moved the path of {@code uri()} away from {@code path()}, the one the
 * router matched, and a filter that reads one while the router reads the other let a request through
 * (BUG-20261205-86).
 */
class HostAuthorityValidationTest {

    private static final String TARGET = "/admin/secret";

    private static final String[] NOT_AUTHORITIES = {
        "x/public?",
        "x/public#",
        "x?",
        "x#",
        "user@x",
        "x:80/public?",
        "[::1]/public?",
        "x y",
        "x\\y",
        "x:8o",
        "x:65536"
    };

    static String[] notAuthorities() {
        return NOT_AUTHORITIES;
    }

    private final AtomicInteger calls = new AtomicInteger();

    private Server server;

    @BeforeEach
    void setUp() {
        server = Server.builder().port(0).handler(this::handle).build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    /** The path of {@code uri()}, then {@code path()}: a server that keeps them apart answers two paths. */
    private Response handle(Request request) {
        calls.incrementAndGet();
        return Response.ok(request.uri().getRawPath() + "|" + request.path());
    }

    // ---- HTTP/1.x ----

    @ParameterizedTest
    @MethodSource("notAuthorities")
    void anHttp11HostThatIsNotAnAuthorityIsRefused(String host) throws IOException {
        String response = exchange("GET " + TARGET + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n");
        assertTrue(response.startsWith("HTTP/1.1 400 "), response);
        assertEquals(0, calls.get(), "the handler must not run");
    }

    @Test
    void anHttp10HostThatIsNotAnAuthorityIsRefused() throws IOException {
        for (String host : NOT_AUTHORITIES) {
            String response = exchange("GET " + TARGET + " HTTP/1.0\r\nHost: " + host + "\r\n\r\n");
            assertTrue(response.startsWith("HTTP/1.1 400 "), host + ": " + response);
        }
        assertEquals(0, calls.get(), "the handler must not run");
    }

    @Test
    void anHttp10RequestWithTwoHostsIsRefused() throws IOException {
        String response = exchange("GET " + TARGET + " HTTP/1.0\r\nHost: a\r\nHost: b\r\n\r\n");
        assertTrue(response.startsWith("HTTP/1.1 400 "), response);
        assertEquals(0, calls.get(), "the handler must not run");
    }

    @Test
    void anHttp10RequestWithoutHostIsServed() throws IOException {
        String response = exchange("GET " + TARGET + " HTTP/1.0\r\n\r\n");
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertTrue(response.endsWith(TARGET + "|" + TARGET), response);
    }

    @ParameterizedTest
    @ValueSource(strings = {"example.org", "example.org:8080", "127.0.0.1:1", "[::1]:8443", "[2001:db8::7]", "x:", ""})
    void anAuthorityIsServedAndTheUriKeepsThePathTheRouterMatched(String host) throws IOException {
        String response =
                exchange("GET " + TARGET + "?q=1 HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n");
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertTrue(response.endsWith(TARGET + "|" + TARGET), response);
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

    // ---- HTTP/2 ----

    @Test
    void anHttp2AuthorityThatIsNotAnAuthorityIsRefusedOnItsStreamAlone() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            int stream = 1;
            for (String authority : NOT_AUTHORITIES) {
                h2.headers(stream, true, block("http", authority));
                h2.flush();
                assertEquals("400", h2.reply(stream).status(), authority);
                stream += 2;
            }
            // The connection lives on: a well-formed request on it is served.
            h2.headers(stream, true, block("http", "127.0.0.1:8080"));
            h2.flush();
            var reply = h2.reply(stream);
            assertEquals("200", reply.status());
            assertEquals(TARGET + "|" + TARGET, reply.body());
        }
        assertEquals(1, calls.get(), "only the well-formed request reaches the handler");
    }

    @Test
    void anHttp2HostFieldThatIsNotAnAuthorityIsRefused() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            // A host field wins over :authority: it is the one uri() reads.
            h2.headers(1, true, concat(block("http", "127.0.0.1"), literalWithoutIndexing("host", "x/public?")));
            h2.flush();
            assertEquals("400", h2.reply(1).status());
        }
        assertEquals(0, calls.get(), "the handler must not run");
    }

    @Test
    void anHttp2RequestWithTwoHostFieldsIsRefused() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(
                    1,
                    true,
                    concat(
                            block("http", "127.0.0.1"),
                            literalWithoutIndexing("host", "a"),
                            literalWithoutIndexing("host", "b")));
            h2.flush();
            assertEquals("400", h2.reply(1).status());
        }
        assertEquals(0, calls.get(), "the handler must not run");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ht tp", "http://x/public?", "1http"})
    void anHttp2SchemeThatIsNotASchemeIsRefused(String scheme) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, block(scheme, "127.0.0.1"));
            h2.flush();
            assertEquals("400", h2.reply(1).status());
        }
        assertEquals(0, calls.get(), "the handler must not run");
    }

    @Test
    void anHttp2IpLiteralAuthorityIsServed() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, block("https", "[::1]:8443"));
            h2.flush();
            var reply = h2.reply(1);
            assertEquals("200", reply.status());
            assertEquals(TARGET + "|" + TARGET, reply.body());
        }
    }

    /** A GET of {@link #TARGET} with this {@code :scheme} and {@code :authority}. */
    private static byte[] block(String scheme, String authority) {
        return concat(
                literalWithoutIndexing(":method", "GET"),
                literalWithoutIndexing(":scheme", scheme),
                literalWithoutIndexing(":authority", authority),
                literalWithoutIndexing(":path", TARGET));
    }
}
