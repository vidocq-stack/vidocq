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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The rules of {@link HttpConnection} on the request head and body, over a loopback socket: the {@code Host} of an
 * absolute-form target (BUG-20261209-119), a body cut short (BUG-20261209-120), a {@code Content-Length} list
 * (BUG-20261209-121) and {@code Connection} read as a token list (BUG-20261209-122). The end-to-end tests of
 * {@code chappe-tests} and {@code chappe-conformance} cover the same rules through the server.
 */
class HttpConnectionFramingTest {

    /** Answers the {@code Host} the handler reads, then {@code path()}. */
    private static final Handler HOST_AND_PATH =
            request -> Response.ok(request.headers().firstOrNull("Host") + "|" + request.path());

    /** Answers a body of unknown length. */
    private static final Handler UNKNOWN_LENGTH = _ -> Response.builder()
            .header("Content-Type", "text/plain")
            .body(Body.of(new ByteArrayInputStream("streamed".getBytes(StandardCharsets.US_ASCII))))
            .build();

    /**
     * An HTTP/1.0 request of the method {@code %s} that keeps its connection, then an HTTP/1.1 request that closes it.
     * Each line ends with CRLF: the {@code \r} escape before each line end of the text block.
     */
    private static final String KEPT_ALIVE_THEN_CLOSE = """
            %s /a HTTP/1.0\r
            Host: h\r
            Connection: keep-alive\r
            \r
            GET /b HTTP/1.1\r
            Host: h\r
            Connection: close\r
            \r
            """;

    /** Answers the body it read whole. */
    private static final Handler ECHO = request ->
            Response.ok(new String(request.body().asInputStream().readAllBytes(), StandardCharsets.US_ASCII));

    @ParameterizedTest
    @CsvSource(
            delimiter = ';',
            nullValues = "null",
            value = {
                "GET http://h.example/x HTTP/1.1|Host: H.EXAMPLE:80; 200; H.EXAMPLE:80|/x",
                "GET https://h.example HTTP/1.1|Host: h.example:443; 200; h.example:443|/",
                "GET http://h.example:8080/x?q HTTP/1.0; 200; h.example:8080|/x",
                "GET /x HTTP/1.1|Host: other.example; 200; other.example|/x",
                "GET http://h.example/x HTTP/1.1|Host: other.example; 400; null",
                "GET http://h.example/x HTTP/1.1|Host: h.example:8080; 400; null",
                "GET http://h.example/x HTTP/1.0|Host: h.example:443; 400; null",
                "GET http://:80/x HTTP/1.1|Host: h.example; 400; null"
            })
    void theHostOfAnAbsoluteFormTargetMustNameItsAuthority(String head, int status, String body) throws IOException {
        String response = exchange(HOST_AND_PATH, lines(head) + "Connection: close\r\n\r\n", false);

        assertTrue(response.startsWith("HTTP/1.1 " + status + " "), response);
        if (body != null) assertTrue(response.endsWith("\r\n\r\n" + body), response);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = ';',
            value = {
                "HTTP/1.1; Connection: close, TE; 1",
                "HTTP/1.1; Connection: TE|Connection: Close; 1",
                "HTTP/1.1; Connection: TE,; 2",
                "HTTP/1.1; Connection: xclose, closed; 2",
                "HTTP/1.1; X-A: close; 2",
                "HTTP/1.0; Connection: TE, keep-alive; 2",
                "HTTP/1.0; Connection: keep-alive, close; 1",
                "HTTP/1.0; Connection: TE; 1"
            })
    void connectionIsAListOfTokens(String version, String fields, int responses) throws IOException {
        String response = exchange(
                HOST_AND_PATH,
                "GET /a " + version + "\r\nHost: h\r\n" + lines(fields) + "\r\n"
                        + "GET /b HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n",
                false);

        assertEquals(responses, response.split("HTTP/1\\.1 ", -1).length - 1, response);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = ';',
            value = {
                "Content-Length: 5, 5; 400",
                "Content-Length: 5,; 400",
                "Content-Length: 5|Content-Length: 5; 400",
                "Content-Length: 9999999999999999999; 400",
                "Content-Length: 05; 400",
                "Content-Length:  5 ; 200"
            })
    void aContentLengthHoldsOneCanonicalValue(String fields, int status) throws IOException {
        String response = exchange(
                ECHO, "POST /e HTTP/1.1\r\nHost: h\r\nConnection: close\r\n" + lines(fields) + "\r\nhello", true);

        assertTrue(response.startsWith("HTTP/1.1 " + status + " "), response);
    }

    @Test
    void aBodyCutShortThatEscapesTheHandlerIsA400() throws IOException {
        String response = exchange(ECHO, "POST /e HTTP/1.1\r\nHost: h\r\nContent-Length: 10\r\n\r\nhello", true);

        assertTrue(response.startsWith("HTTP/1.1 400 "), response);
        assertTrue(response.toLowerCase(Locale.ROOT).contains("\r\nconnection: close\r\n"), response);
    }

    @Test
    void anotherFailureAfterABodyCutShortIsA500() throws IOException {
        Handler caughtThenFailed = request -> {
            try {
                request.body().asInputStream().readAllBytes();
            } catch (IOException _) {
                // the application handles the cut body, then fails on its own
            }
            throw new IllegalStateException("a bug of the application");
        };
        String response =
                exchange(caughtThenFailed, "POST /e HTTP/1.1\r\nHost: h\r\nContent-Length: 10\r\n\r\nhello", true);

        assertTrue(response.startsWith("HTTP/1.1 500 "), response);
    }

    /**
     * HTTP/1.0 has no chunked encoding (BUG-20261210-72): a body of unknown length to an HTTP/1.0 request that keeps
     * its connection is sent as it is and ends the connection; the request pipelined after it is not served.
     */
    @Test
    void aBodyOfUnknownLengthEndsAnHttp10KeptAliveConnection() throws IOException {
        String response = exchange(UNKNOWN_LENGTH, KEPT_ALIVE_THEN_CLOSE.formatted("GET"), false);
        String lower = response.toLowerCase(Locale.ROOT);

        assertEquals(1, response.split("HTTP/1\\.1 ", -1).length - 1, response);
        assertFalse(lower.contains("transfer-encoding"), response);
        assertTrue(lower.contains("\r\nconnection: close\r\n"), response);
        assertTrue(response.endsWith("\r\n\r\nstreamed"), response);
    }

    /** A HEAD answer has no body to delimit: the HTTP/1.0 connection stays open for the next request. */
    @Test
    void aHeadAnswerKeepsAnHttp10KeptAliveConnection() throws IOException {
        String response = exchange(UNKNOWN_LENGTH, KEPT_ALIVE_THEN_CLOSE.formatted("HEAD"), false);

        assertEquals(2, response.split("HTTP/1\\.1 ", -1).length - 1, response);
    }

    /**
     * A transfer coding of the application that does not end with {@code chunked} leaves the end of the connection as
     * the only end of the body (RFC 9112 §6.3): the response says {@code Connection: close} and the connection ends,
     * where the client waited for an end that never came; the request pipelined after it is not served
     * (BUG-20261211-20).
     */
    @Test
    void aTransferCodingOfTheApplicationThatIsNotChunkedEndsTheConnection() throws IOException {
        Handler gzipCoded = _ -> Response.builder()
                .header("Transfer-Encoding", "gzip")
                .body(Body.of("coded".getBytes(StandardCharsets.US_ASCII)))
                .build();

        String response =
                exchange(gzipCoded, KEPT_ALIVE_THEN_CLOSE.formatted("GET").replace("HTTP/1.0", "HTTP/1.1"), false);

        assertEquals(1, response.split("HTTP/1\\.1 ", -1).length - 1, response);
        assertTrue(response.toLowerCase(Locale.ROOT).contains("\r\nconnection: close\r\n"), response);
        assertTrue(response.endsWith("\r\n\r\ncoded"), response);
    }

    /**
     * A body the application says it chunked is written as the application gives it: Chappe does not check its framing.
     * A body that is not framed as it says, or framed by bytes a client sent, would end where the client is told and
     * leave the rest of it read as the next response. The connection ends after it, so nothing of a later response
     * follows on it; the request pipelined after it is not served (BUG-20261211-56).
     */
    @Test
    void aBodyTheApplicationChunkedItselfEndsTheConnection() throws IOException {
        Handler unframed = _ -> Response.builder()
                .header("Transfer-Encoding", "chunked")
                .body(Body.of(
                        "0\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII)))
                .build();

        String response =
                exchange(unframed, KEPT_ALIVE_THEN_CLOSE.formatted("GET").replace("HTTP/1.0", "HTTP/1.1"), false);

        String lower = response.toLowerCase(Locale.ROOT);
        assertTrue(lower.contains("\r\nconnection: close\r\n"), response);
        assertEquals(1, lower.split("transfer-encoding: chunked", -1).length - 1, "one answer: " + response);
    }

    /**
     * An HTTP/1.0 client is never sent {@code Transfer-Encoding} (RFC 9112 §6.1): a body the application chunked
     * reaches it decoded, delimited by the end of the connection; one under another coding, which it could not decode,
     * is refused with {@code 500} (BUG-20261211-57).
     */
    @ParameterizedTest
    @CsvSource(
            delimiter = ';',
            value = {"chunked; 5\\r\\nhello\\r\\n0\\r\\n\\r\\n; 200; hello", "gzip; coded; 500; Internal Server Error"})
    void anHttp10ClientIsNeverSentATransferEncoding(String coding, String body, int status, String received)
            throws IOException {
        Handler coded = _ -> Response.builder()
                .header("Transfer-Encoding", coding)
                .body(Body.of(body.replace("\\r\\n", "\r\n").getBytes(StandardCharsets.US_ASCII)))
                .build();

        String response = exchange(coded, "GET /a HTTP/1.0\r\nHost: h\r\n\r\n", false);

        String lower = response.toLowerCase(Locale.ROOT);
        assertTrue(response.startsWith("HTTP/1.1 " + status + " "), response);
        assertFalse(lower.contains("transfer-encoding"), response);
        assertTrue(lower.contains("\r\nconnection: close\r\n"), response);
        assertTrue(response.endsWith("\r\n\r\n" + received), response);
    }

    /**
     * A body of known length whose stream ends short, the whole response still in the write buffer: the client gets a
     * {@code 500}, not a head and part of a body cut by the end of the connection, nor nothing at all.
     */
    @Test
    void aBodyShortOfItsLengthIsAnsweredWithAServerError() throws IOException {
        Handler shortBody = _ -> Response.builder()
                .header("X-A", "1")
                .body(Body.of(new ByteArrayInputStream("hello".getBytes(StandardCharsets.US_ASCII)), 20))
                .build();

        String response = exchange(shortBody, "GET / HTTP/1.1\r\nHost: a\r\n\r\n", false);

        assertTrue(response.startsWith("HTTP/1.1 500 "), response);
        assertFalse(response.contains("hello"), response);
    }

    /** {@code a|b} as the field lines {@code a CRLF b CRLF}. */
    private static String lines(String fields) {
        return String.join("\r\n", fields.split("\\|", -1)) + "\r\n";
    }

    /**
     * Serves one connection with {@code handler}, sends {@code request}, half-closes when asked, and reads up to the
     * connection's close.
     */
    private static String exchange(Handler handler, String request, boolean halfClose) throws IOException {
        try (var server = ServerSocketChannel.open()) {
            server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            try (var client = new Socket(
                            InetAddress.getLoopbackAddress(), server.socket().getLocalPort());
                    var accepted = server.accept()) {
                client.setSoTimeout(10_000);
                var http = new HttpConnection(accepted, handler, ServerConfig.DEFAULT);
                Thread.ofVirtual().start(http::run);
                client.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
                client.getOutputStream().flush();
                if (halfClose) client.shutdownOutput();
                return new String(client.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            }
        }
    }
}
