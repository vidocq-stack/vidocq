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
package io.vidocq.transport.chappe.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.ServerConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The HTTP/1.1 request head parser (RFC 9112 §2-§5), byte by byte and over larger reads. */
class HttpRequestParserTest {

    private final HttpRequestParser parser = new HttpRequestParser();
    private final HttpRequestImpl request = new HttpRequestImpl();

    @ParameterizedTest
    @ValueSource(ints = {1, 3, 4096})
    void parsesTheRequestLineAndTheHeaders(int sliceSize) throws Exception {
        var channel = new SlicedChannel("""
                GET /path?x=1 HTTP/1.1\r
                host: example.org\r
                X-Empty:\r
                X-Blank:   \r
                X-Padded: \t value \t\r
                \r
                """, sliceSize);

        assertEquals(ParseResult.COMPLETE, parse(emptyBuffer(), channel));
        assertEquals(HttpMethod.GET, request.method());
        assertEquals("/path?x=1", request.rawUri);
        assertEquals(HttpVersion.HTTP_1_1, request.version());
        assertEquals("example.org", request.headers().firstOrNull("Host"));
        assertEquals("", request.headers().firstOrNull("X-Empty"));
        assertEquals("", request.headers().firstOrNull("X-Blank"));
        assertEquals("value", request.headers().firstOrNull("X-Padded"));
    }

    @Test
    void ignoresEmptyLinesBeforeTheRequestLine() throws Exception {
        var channel = new SlicedChannel("\r\n\r\nPOST / HTTP/1.0\r\nContent-Length: 0\r\n\r\n", 1);

        assertEquals(ParseResult.COMPLETE, parse(emptyBuffer(), channel));
        assertEquals(HttpMethod.POST, request.method());
        assertEquals("/", request.rawUri);
        assertEquals(HttpVersion.HTTP_1_0, request.version());
        assertEquals("0", request.headers().firstOrNull("Content-Length"));
    }

    /**
     * A bare LF, anywhere in the head, is refused (RFC 9112 §2.2 lets a recipient refuse it): it used to end a line,
     * where a front proxy that keeps it inside a value, or replaces it with SP, reads one field where Chappe read two,
     * {@code Content-Length} or {@code Transfer-Encoding} among them (BUG-20261209-121).
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "\nGET / HTTP/1.1\r\nHost: h\r\n\r\n",
                "GET / HTTP/1.1\nHost: h\r\n\r\n",
                "GET / HTTP/1.1\r\nHost: h\nContent-Length: 5\r\n\r\n",
                "GET / HTTP/1.1\r\nX-A: 1\nTransfer-Encoding: chunked\r\n\r\n",
                "GET / HTTP/1.1\r\nHost: h\r\nX-Empty:\n\r\n",
                "GET / HTTP/1.1\r\nHost: h\r\n\n",
                "POST / HTTP/1.0\nContent-Length: 0\n\n"
            })
    void refusesABareLf(String sent) {
        var buffer = emptyBuffer();
        var channel = new SlicedChannel(sent, 3);

        var e = assertThrows(ParseException.class, () -> parse(buffer, channel));
        assertEquals(400, e.statusCode().code());
    }

    /** The four forms of RFC 9112 §3.2, kept as sent. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "GET /",
                "GET //admin/public?q=1",
                "GET /a:b@c!$&'()*+,;=~%41",
                "GET /a|b",
                "OPTIONS *",
                "CONNECT example.com:443",
                "CONNECT [::1]:8443",
                "GET http://h.example:8080/x?y",
                "GET HTTPS://h.example",
                "GET http://h.example?q"
            })
    void acceptsATargetOfEachForm(String requestLine) throws Exception {
        var channel = new SlicedChannel(requestLine + " HTTP/1.1\r\nHost: h\r\n\r\n", 5);

        assertEquals(ParseResult.COMPLETE, parse(emptyBuffer(), channel));
        assertEquals(requestLine.substring(requestLine.indexOf(' ') + 1), request.rawUri);
    }

    @Test
    void stopsAtTheEndOfTheHeadAndLeavesPipelinedBytesInTheBuffer() throws Exception {
        var buffer = bufferOf("GET /a HTTP/1.1\r\nHost: h\r\n\r\nGET /b HTTP/1.1\r\nHost: h\r\n\r\n");
        var channel = new SlicedChannel("", 1);

        assertEquals(ParseResult.COMPLETE, parse(buffer, channel));
        assertEquals("/a", request.rawUri);

        parser.reset();
        request.reset();
        assertEquals(ParseResult.COMPLETE, parse(buffer, channel));
        assertEquals("/b", request.rawUri);
        assertEquals(0, buffer.remaining());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "GET / HTTP/1.1\r\nHost: h\r\n"})
    void reportsAConnectionClosedBeforeTheEndOfTheHead(String sent) throws Exception {
        assertEquals(ParseResult.CONNECTION_CLOSED, parse(emptyBuffer(), new SlicedChannel(sent, 2)));
    }

    @ParameterizedTest
    @MethodSource("malformedRequests")
    void refusesAMalformedRequestWithItsStatus(String sent, int status) {
        var buffer = emptyBuffer();
        var channel = new SlicedChannel(sent, 7);

        var e = assertThrows(ParseException.class, () -> parse(buffer, channel));
        assertEquals(status, e.statusCode().code());
    }

    static Stream<Arguments> malformedRequests() {
        return Stream.of(
                Arguments.of("GE\rT / HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET /a\nb HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET / HTTP/2.0\r\n\r\n", 400),
                Arguments.of("GET / HTTP/1.1\r\nHost: h\r\n folded\r\n\r\n", 400),
                Arguments.of("GET / HTTP/1.1\r\nHost : h\r\n\r\n", 400),
                Arguments.of("GET / HTTP/1.1\r\nHost\r\n\r\n", 400),
                Arguments.of("BREW / HTTP/1.1\r\n\r\n", 501),
                // A target of none of the four forms, or with a fragment (RFC 9112 §3.2, BUG-20261205-86)
                Arguments.of("GET  HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET /admin#/public HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET javascript:/admin HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET admin HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET * HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET http://a@evil/ HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET http:///x HTTP/1.1\r\n\r\n", 400),
                // An absolute-form names a host: an empty one before the port is no host (BUG-20261209-119)
                Arguments.of("GET http://:80/x HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET http://:/x HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET https://: HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET http://h:99999/x HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET ftp://h/x HTTP/1.1\r\n\r\n", 400),
                Arguments.of("CONNECT /x HTTP/1.1\r\n\r\n", 400),
                Arguments.of("CONNECT h HTTP/1.1\r\n\r\n", 400),
                Arguments.of("CONNECT h: HTTP/1.1\r\n\r\n", 400),
                Arguments.of("GET / HTTP/1.1\r\nX-Big: " + "a".repeat(8192) + "\r\n\r\n", 431),
                Arguments.of("GET / HTTP/1.1\r\n" + "X-H: v\r\n".repeat(101) + "\r\n", 431));
    }

    /**
     * A CR not followed by LF, anywhere in the head, is refused (RFC 9112 §2.2): it used to be dropped, so
     * {@code Content-Length: 4<CR>2} read as 42 and a line starting with a CR became a field (BUG-20261205-104).
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "\rGET / HTTP/1.1\r\nHost: h\r\n\r\n",
                "\r\rGET / HTTP/1.1\r\nHost: h\r\n\r\n",
                "GET / HTTP/1.1\r\r\nHost: h\r\n\r\n",
                "GET / HTTP/1.1\r\nHost: h\r\nContent-Length: 4\r2\r\n\r\n",
                "GET / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chun\rked\r\n\r\n",
                "GET / HTTP/1.1\r\nHost: h\r\n\rContent-Length: 42\r\n\r\n",
                "GET / HTTP/1.1\r\nHost: h\r\nX-A:\r 1\r\n\r\n",
                "GET / HTTP/1.1\r\nHost: h\r\nX-A: 1\r\r\n\r\n",
                "GET / HTTP/1.1\r\nHost: h\r\n\r\r\n",
            })
    void refusesABareCr(String sent) {
        assertRefusedWith400(sent);
    }

    /**
     * A control byte other than HTAB in a field value, before or inside it, is refused (RFC 9110 §5.5): {@code
     * Content-Length: <0x01>42<0x00>} used to read as 42 once trimmed (BUG-20261205-104).
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "Content-Length: \u000142\u0000",
                "Content-Length: \u000b5\u000c",
                "Content-Length: 5\u0000",
                "Transfer-Encoding: \u0000chunked",
                "X-A: a\u0000b",
                "X-A: a\u001bb",
                "X-A: a\u007fb",
                "X-A:\u0001",
            })
    void refusesAControlByteInAFieldValue(String field) {
        assertRefusedWith400("POST / HTTP/1.1\r\nHost: h\r\n" + field + "\r\n\r\n");
    }

    /** A field name is a token (RFC 9110 §5.1): another byte made a field no proxy reads the same way. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                ": v",
                "Content-Length\u000b: 5",
                "Content\u0000-Length: 5",
                "X/Y: v",
                "X(Y): v",
                "X\u00e9: v",
                "\"X\": v",
            })
    void refusesAFieldNameThatIsNotAToken(String field) {
        assertRefusedWith400("POST / HTTP/1.1\r\nHost: h\r\n" + field + "\r\n\r\n");
    }

    /** What legitimate clients send keeps working: obs-text and HTAB in values, every tchar in names. */
    @ParameterizedTest
    @ValueSource(ints = {1, 4096})
    void acceptsObsTextAndHtabInValuesAndEveryTcharInNames(int sliceSize) throws Exception {
        var channel = new SlicedChannel("""
                GET / HTTP/1.1\r\n\
                Host: h\r\n\
                X-Latin: caf\u00e9 \u00ff\u0080\r\n\
                X-Tab: a\tb\r\n\
                X-!#$%&'*+.^_`|~09az: "q" (c) <v>\r\n\
                \r\n\
                """, sliceSize);

        assertEquals(ParseResult.COMPLETE, parse(emptyBuffer(), channel));
        assertEquals("caf\u00e9 \u00ff\u0080", request.headers().firstOrNull("X-Latin"));
        assertEquals("a\tb", request.headers().firstOrNull("X-Tab"));
        assertEquals("\"q\" (c) <v>", request.headers().firstOrNull("X-!#$%&'*+.^_`|~09az"));
    }

    /**
     * A method is a case-sensitive token (RFC 9110 §9.1): {@code head} is not {@code HEAD}, so a front proxy that
     * waits for the body of a response to {@code head} never gets the one Chappe leaves out (BUG-20261205-104).
     */
    @ParameterizedTest
    @ValueSource(strings = {"head", "Head", "get", "Post", "connect"})
    void refusesAMethodInAnotherCaseAsUnknown(String method) {
        assertRefusedWith(method + " / HTTP/1.1\r\nHost: h\r\n\r\n", 501);
    }

    /**
     * A request line that is malformed past an unknown method is a {@code 400}: the method is unknown only in a request
     * line that is one. {@code INVALID CONNECTION PREFACE} was answered {@code 501}, its method echoed in the body
     * (BUG-20261211-15).
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "INVALID CONNECTION PREFACE\r\n\r\n",
                "BREW / HTTP/9.9\r\nHost: h\r\n\r\n",
                "BREW / XYZZY\r\nHost: h\r\n\r\n",
                "BREW /a#b HTTP/1.1\r\nHost: h\r\n\r\n"
            })
    void refusesAMalformedRequestLineWithAnUnknownMethodWith400(String sent) {
        assertRefusedWith400(sent);
    }

    /** Neither the method nor the version is echoed in the error body: they are bytes of the client. */
    @ParameterizedTest
    @ValueSource(strings = {"BREW / HTTP/1.1\r\nHost: h\r\n\r\n", "GET / XYZZY\r\nHost: h\r\n\r\n"})
    void anErrorOfTheRequestLineDoesNotEchoIt(String sent) {
        var buffer = emptyBuffer();
        var channel = new SlicedChannel(sent, 4096);

        var e = assertThrows(ParseException.class, () -> parse(buffer, channel));
        assertFalse(e.getMessage().contains("BREW"), e.getMessage());
        assertFalse(e.getMessage().contains("XYZZY"), e.getMessage());
    }

    /** A method that is not a token is malformed, not unknown (BUG-20261205-104). */
    @ParameterizedTest
    @ValueSource(
            strings = {" / HTTP/1.1", "GET\t/ HTTP/1.1", "G(T / HTTP/1.1", "GE\u0000T / HTTP/1.1", "GÉT / HTTP/1.1"})
    void refusesAMethodThatIsNotAToken(String requestLine) {
        assertRefusedWith400(requestLine + "\r\nHost: h\r\n\r\n");
    }

    /**
     * A control byte in the request target is refused, HTAB and DEL included (RFC 9112 §3.2): a front proxy may end
     * the target at it, or strip it, and route another path than Chappe (BUG-20261205-104).
     */
    @ParameterizedTest
    @ValueSource(strings = {"/a\tb", "/a\u0000b", "/a\u000bb", "/a\u001bb", "/a\u007fb", "/path\u000bHTTP/1.0"})
    void refusesAControlByteInTheTarget(String target) {
        assertRefusedWith400("GET " + target + " HTTP/1.1\r\nHost: h\r\n\r\n");
    }

    /** Bytes above 0x7F in the target are kept, as before: some clients send UTF-8 unencoded. */
    @Test
    void acceptsNonAsciiBytesInTheTarget() throws Exception {
        var channel = new SlicedChannel("GET /caféÿ HTTP/1.1\r\nHost: h\r\n\r\n", 3);

        assertEquals(ParseResult.COMPLETE, parse(emptyBuffer(), channel));
        assertEquals("/caféÿ", request.rawUri);
    }

    private void assertRefusedWith400(String sent) {
        assertRefusedWith(sent, 400);
    }

    private void assertRefusedWith(String sent, int status) {
        for (int sliceSize : new int[] {1, 4096}) {
            parser.reset();
            request.reset();
            var buffer = emptyBuffer();
            var channel = new SlicedChannel(sent, sliceSize);

            var e = assertThrows(ParseException.class, () -> parse(buffer, channel), sent);
            assertEquals(status, e.statusCode().code(), sent);
        }
    }

    @Test
    void refusesAUriLongerThanItsLimitWith414() {
        var config = withMaxHeaderSize(64 * 1024);
        var buffer = emptyBuffer();
        var channel = new SlicedChannel("GET /" + "a".repeat(8192) + " HTTP/1.1\r\n\r\n", 4096);

        var e = assertThrows(ParseException.class, () -> parser.parse(buffer, channel, request, config));
        assertEquals(414, e.statusCode().code());
    }

    @Test
    void aParserNotResetTakesOneByteAndReportsComplete() throws Exception {
        var buffer = bufferOf("GET / HTTP/1.1\r\nHost: h\r\n\r\nXY");

        assertEquals(ParseResult.COMPLETE, parse(buffer, new SlicedChannel("", 1)));
        assertEquals(ParseResult.COMPLETE, parse(buffer, new SlicedChannel("", 1)));
        assertEquals(1, buffer.remaining());
    }

    private ParseResult parse(ByteBuffer buffer, ReadableByteChannel channel) throws ParseException, IOException {
        return parser.parse(buffer, channel, request, ServerConfig.DEFAULT);
    }

    private static ServerConfig withMaxHeaderSize(int maxHeaderSize) {
        var d = ServerConfig.DEFAULT;
        return new ServerConfig(
                d.host(),
                d.port(),
                d.backlog(),
                d.readTimeout(),
                d.writeTimeout(),
                d.idleTimeout(),
                d.maxRequestSize(),
                maxHeaderSize,
                d.maxDrainSize(),
                d.sslContext(),
                d.clientAuth(),
                d.alpnProtocols(),
                d.shutdownGracePeriod(),
                d.exposeBuildInfo());
    }

    private static ByteBuffer emptyBuffer() {
        return ByteBuffer.allocate(16 * 1024).flip();
    }

    private static ByteBuffer bufferOf(String bytes) {
        return emptyBuffer()
                .clear()
                .put(bytes.getBytes(StandardCharsets.ISO_8859_1))
                .flip();
    }
}
