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

    /**
     * The authority and the path of {@code uri()}, then {@code path()}: a server that keeps the paths apart answers
     * two of them.
     */
    private Response handle(Request request) {
        calls.incrementAndGet();
        return Response.ok(request.uri().getRawAuthority() + "|" + request.uri().getRawPath() + "|" + request.path());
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

    // ---- HTTP/1.x request targets ----

    /** {@code //admin/public} is an origin-form path; without a host, {@code uri()} read {@code admin} as its authority. */
    @ParameterizedTest
    @ValueSource(strings = {"HTTP/1.0\r\n", "HTTP/1.1\r\nHost:\r\n"})
    void aTargetThatStartsWithTwoSlashesNeverNamesAnAuthority(String versionAndHost) throws IOException {
        String response = exchange("GET //admin/public " + versionAndHost + "Connection: close\r\n\r\n");
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertTrue(response.endsWith("null|//admin/public|//admin/public"), response);
    }

    /**
     * A target that is no origin-form, no {@code http(s)} absolute-form without userinfo, no {@code *} of an
     * {@code OPTIONS} and no authority-form of a {@code CONNECT} gets 400 (RFC 9112 §3.2); so does a {@code #}.
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "GET /admin#/public",
                "GET //admin#/public",
                "GET javascript:/admin",
                "GET admin/secret",
                "GET *",
                "GET example.com:443",
                "GET http://a@evil.example/admin",
                "GET http:///admin",
                "GET ftp://h/admin",
                "CONNECT /admin",
                "CONNECT example.com",
                "OPTIONS *x"
            })
    void aTargetOfNoFormIsRefused(String requestLine) throws IOException {
        for (String versionAndHost : new String[] {"HTTP/1.0\r\n", "HTTP/1.1\r\nHost: h\r\n"}) {
            String response = exchange(requestLine + " " + versionAndHost + "Connection: close\r\n\r\n");
            assertTrue(response.startsWith("HTTP/1.1 400 "), requestLine + ": " + response);
        }
        assertEquals(0, calls.get(), "the handler must not run");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "OPTIONS * HTTP/1.1\r\nHost: h",
                "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443",
                "CONNECT [::1]:443 HTTP/1.1\r\nHost: [::1]:443",
                "GET http://h.example:8080/admin/secret?q=1 HTTP/1.1\r\nHost: other",
                "GET HTTPS://h.example/admin/secret HTTP/1.0"
            })
    void eachFormIsServed(String head) throws IOException {
        String response = exchange(head + "\r\nConnection: close\r\n\r\n");
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
        assertEquals(1, calls.get());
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
            assertEquals("127.0.0.1:8080|" + TARGET + "|" + TARGET, reply.body());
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
            assertEquals("[::1]:8443|" + TARGET + "|" + TARGET, reply.body());
        }
    }

    /** Without {@code :authority}, or with an empty one, {@code uri()} read {@code admin} as its authority. */
    @Test
    void anHttp2PathThatStartsWithTwoSlashesNeverNamesAnAuthority() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            // One stream at a time: reply() skips the frames of the other streams.
            int stream = 1;
            for (String authority : new String[] {"", null}) {
                h2.headers(stream, true, block("GET", authority, "//admin/public"));
                h2.flush();
                var reply = h2.reply(stream);
                assertEquals("200", reply.status(), String.valueOf(authority));
                assertEquals("null|//admin/public|//admin/public", reply.body());
                stream += 2;
            }
        }
    }

    /** {@code :path} is an origin-form, or {@code *} for {@code OPTIONS} (RFC 9113 §8.3.1), without {@code #}. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "/admin#/public",
                "javascript:/admin",
                "admin",
                "*",
                "http://h/admin",
                "example.com:443",
                // a space or a control byte, as in an HTTP/1.1 target (BUG-20261205-104)
                "/a b",
                "/a\tb",
                "/a\u0000b",
                "/a\u007fb"
            })
    void anHttp2PathOfNoFormIsRefused(String path) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, block("GET", "127.0.0.1", path));
            h2.flush();
            assertEquals("400", h2.reply(1).status(), path);
        }
        assertEquals(0, calls.get(), "the handler must not run");
    }

    /**
     * {@code :method} is case-sensitive (RFC 9110 §9.1): {@code get} or {@code BREW} is a method Chappe does not
     * implement, answered {@code 501} on its stream alone. Either used to fail the whole connection with
     * {@code GOAWAY(INTERNAL_ERROR)} and a {@code WARNING}, or, for {@code get}, be served as {@code GET}
     * (BUG-20261205-104).
     */
    @Test
    void anHttp2MethodInAnotherCaseOrUnknownIsNotImplementedOnItsStreamAlone() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            int stream = 1;
            for (String method : new String[] {"get", "Head", "BREW"}) {
                h2.headers(stream, true, block(method, "127.0.0.1", TARGET));
                h2.flush();
                assertEquals("501", h2.reply(stream).status(), method);
                stream += 2;
            }
            h2.headers(stream, true, block("GET", "127.0.0.1", TARGET));
            h2.flush();
            assertEquals("200", h2.reply(stream).status());
        }
        assertEquals(1, calls.get(), "only the GET reaches the handler");
    }

    /** A {@code :method} that is not a token is malformed (RFC 9113 §8.3.1), on its stream alone (BUG-20261205-104). */
    @ParameterizedTest
    @ValueSource(strings = {"", "G T", "GE\tT", "G(T", "GE\u0000T"})
    void anHttp2MethodThatIsNotATokenIsRefused(String method) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, block(method, "127.0.0.1", TARGET));
            h2.flush();
            assertEquals("400", h2.reply(1).status(), method);
        }
        assertEquals(0, calls.get(), "the handler must not run");
    }

    @Test
    void anHttp2AsteriskOptionsIsServed() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, block("OPTIONS", "127.0.0.1", "*"));
            h2.flush();
            assertEquals("200", h2.reply(1).status());
        }
    }

    /**
     * A {@code host} field that identifies an entity differing from the {@code :authority} makes the request malformed
     * (RFC 9113 §8.3.1): 400 on its stream alone. The host used to win over the authority and be served (the server
     * built {@code uri()} from it, BUG-20261205-86), whatever entity it named (BUG-20261206-01).
     */
    @Test
    void anHttp2HostThatNamesAnotherEntityThanTheAuthorityIsRefused() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            int stream = 1;
            for (String[] pair : new String[][] {
                {"127.0.0.1", "evil.example"},
                {"example.org:8080", "example.org:8081"},
                {"example.org", "example.org:8080"},
                {"[::1]:8443", "[::1]"},
            }) {
                h2.headers(stream, true, concat(block("http", pair[0]), literalWithoutIndexing("host", pair[1])));
                h2.flush();
                assertEquals("400", h2.reply(stream).status(), pair[0] + " vs " + pair[1]);
                stream += 2;
            }
            // The connection lives on: a well-formed request on it is served.
            h2.headers(stream, true, block("http", "127.0.0.1"));
            h2.flush();
            assertEquals("200", h2.reply(stream).status());
        }
        assertEquals(1, calls.get(), "only the well-formed request reaches the handler");
    }

    /**
     * The same entity spelled differently is served (RFC 9113 §8.3.1, scheme-based normalization of RFC 3986 §6.2):
     * the host case-insensitive, the default port of the scheme dropped, the port a number whatever its leading zeros.
     */
    @Test
    void anHttp2HostThatNamesTheSameEntityAsTheAuthorityIsServed() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            int stream = 1;
            for (String[] pair : new String[][] {
                {"example.org:80", "EXAMPLE.ORG"},
                {"example.org", "example.org:00080"},
                {"EXAMPLE.ORG:80", "example.org"},
                {"[2001:DB8::7]:8443", "[2001:db8::7]:8443"},
            }) {
                h2.headers(stream, true, concat(block("http", pair[0]), literalWithoutIndexing("host", pair[1])));
                h2.flush();
                var reply = h2.reply(stream);
                assertEquals("200", reply.status(), pair[0] + " vs " + pair[1]);
                assertEquals(pair[1] + "|" + TARGET + "|" + TARGET, reply.body());
                stream += 2;
            }
        }
        assertEquals(4, calls.get(), "every request reaches the handler");
    }

    /**
     * A field whose name or value breaks the HTTP/2 field syntax (RFC 9113 §8.2.1) makes the request malformed: 400
     * on its stream alone. An empty name used to end the whole connection with {@code GOAWAY(INTERNAL_ERROR)} and a
     * {@code WARNING} per frame ({@code StringIndexOutOfBounds} at {@code name.charAt(0)}), and an uppercase name or a
     * control byte in a value was served (BUG-20261206-01).
     */
    @Test
    void anHttp2FieldOfNoSyntaxIsRefusedOnItsStreamAlone() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            int stream = 1;
            for (String[] field : new String[][] {
                {"", "x"}, // no name at all
                {"X-Foo", "bar"}, // an uppercase name
                {"Connection", "close"}, // an uppercase connection-specific name
                {"x:y", "v"}, // a colon in a regular name
                {"x y", "v"}, // a space in a name
                {"x", "a\u0000b"}, // NUL in a value
                {"x", "a\r\nb"}, // CR and LF in a value
                {"x", " a"}, // a value starting with SP
                {"x", "a\t"}, // a value ending with HTAB
            }) {
                h2.headers(
                        stream, true, concat(block("http", "127.0.0.1"), literalWithoutIndexing(field[0], field[1])));
                h2.flush();
                assertEquals("400", h2.reply(stream).status(), "'" + field[0] + "': '" + field[1] + "'");
                stream += 2;
            }
            // The connection lives on: a well-formed request on it is served.
            h2.headers(stream, true, block("http", "127.0.0.1"));
            h2.flush();
            assertEquals("200", h2.reply(stream).status());
        }
        assertEquals(1, calls.get(), "only the well-formed request reaches the handler");
    }

    /**
     * A pseudo-header value that breaks the field syntax (RFC 9113 §8.2.1) makes the request malformed too, on its
     * stream alone: the dedicated checks of :method, :path, :scheme and :authority already refuse most of them, and
     * the value syntax closes the rest (BUG-20261206-01).
     */
    @ParameterizedTest
    @ValueSource(strings = {"a\u0000b", "a\r\nb", " a", "a "})
    void anHttp2PseudoHeaderValueOfNoSyntaxIsRefused(String value) throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(
                    1,
                    true,
                    concat(
                            literalWithoutIndexing(":method", "GET"),
                            literalWithoutIndexing(":scheme", "http"),
                            literalWithoutIndexing(":authority", "127.0.0.1"),
                            literalWithoutIndexing(":path", value)));
            h2.flush();
            assertEquals("400", h2.reply(1).status());
        }
        assertEquals(0, calls.get(), "the handler must not run");
    }

    /** A GET of {@link #TARGET} with this {@code :scheme} and {@code :authority}. */
    private static byte[] block(String scheme, String authority) {
        return concat(
                literalWithoutIndexing(":method", "GET"),
                literalWithoutIndexing(":scheme", scheme),
                literalWithoutIndexing(":authority", authority),
                literalWithoutIndexing(":path", TARGET));
    }

    /** A request over {@code http} with this method, {@code :authority} ({@code null}: none) and {@code :path}. */
    private static byte[] block(String method, String authority, String path) {
        return concat(
                literalWithoutIndexing(":method", method),
                literalWithoutIndexing(":scheme", "http"),
                authority == null ? new byte[0] : literalWithoutIndexing(":authority", authority),
                literalWithoutIndexing(":path", path));
    }
}
