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

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.Test;

/**
 * A response never goes out with both {@code Content-Length} and {@code Transfer-Encoding} (RFC 9112 §6.2): a
 * recipient that reads the one a proxy did not would split the stream elsewhere (BUG-20261210-143).
 */
class HttpResponseWriterFramingTest {

    private static final byte[] HELLO = "hello".getBytes(StandardCharsets.US_ASCII);

    @Test
    void aBodyOfUnknownLengthIsChunkedWithoutTheContentLengthOfTheApplication() throws IOException {
        var response = Response.builder()
                .header("Content-Type", "text/plain")
                .header("Content-Length", "5")
                .body(Body.of(new ByteArrayInputStream(HELLO), -1))
                .build();

        String wire = write(response, true);

        List<String> head = head(wire);
        assertTrue(head.contains("transfer-encoding: chunked"), wire);
        assertFalse(hasField(head, "content-length"), wire);
        assertTrue(wire.endsWith("5\r\nhello\r\n0\r\n\r\n"), wire);
    }

    @Test
    void aTransferEncodingOfTheApplicationGetsNoContentLength() throws IOException {
        byte[] chunked = "5\r\nhello\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        var response = Response.builder()
                .header("Transfer-Encoding", "chunked")
                .header("Content-Length", "5")
                .body(Body.of(chunked))
                .build();

        String wire = write(response, true);

        List<String> head = head(wire);
        assertEquals(
                1, head.stream().filter(l -> l.startsWith("transfer-encoding:")).count(), wire);
        assertFalse(hasField(head, "content-length"), "neither Chappe's nor the application's: " + wire);
    }

    @Test
    void aKnownLengthKeepsTheContentLengthOfTheApplication() throws IOException {
        var response = Response.builder()
                .header("Content-Length", "5")
                .body(Body.of(HELLO))
                .build();

        String wire = write(response, true);

        List<String> head = head(wire);
        assertEquals(
                1, head.stream().filter(l -> l.startsWith("content-length:")).count(), wire);
        assertFalse(hasField(head, "transfer-encoding"), wire);
    }

    @Test
    void aBodyOfUnknownLengthOnAClosingConnectionKeepsTheContentLengthOfTheApplication() throws IOException {
        var response = Response.builder()
                .header("Content-Length", "5")
                .body(Body.of(new ByteArrayInputStream(HELLO), -1))
                .build();

        String wire = write(response, false);

        List<String> head = head(wire);
        assertTrue(head.contains("content-length: 5"), wire);
        assertFalse(hasField(head, "transfer-encoding"), wire);
    }

    /**
     * A {@code Content-Length} of the application that is not the length of the body it sends is replaced by that
     * length: sent as it was, {@code 5} with 10 bytes left 5 bytes on the connection, which the client read as the
     * start of the next response (BUG-20261211-19).
     */
    @Test
    void aContentLengthOfTheApplicationThatIsNotTheBodyLengthIsReplaced() throws IOException {
        for (String declared : new String[] {"5", "20", "abc"}) {
            var response = Response.builder()
                    .header("Content-Length", declared)
                    .body(Body.of("helloworld".getBytes(StandardCharsets.US_ASCII)))
                    .build();

            String wire = write(response, true);

            List<String> head = head(wire);
            assertEquals(List.of("content-length: 10"), fields(head, "content-length"), wire);
            assertTrue(wire.endsWith("\r\n\r\nhelloworld"), wire);
        }
    }

    /** A {@code HEAD} sends no body: the application's {@code Content-Length} names the body a GET would get. */
    @Test
    void aContentLengthOfTheApplicationIsKeptForAHead() throws IOException {
        var response = Response.builder().header("Content-Length", "1234").build();

        String wire = write(response, true, HttpMethod.HEAD);

        assertEquals(List.of("content-length: 1234"), fields(head(wire), "content-length"), wire);
    }

    /**
     * A {@code HEAD} answered with no body and no {@code Content-Length} gets none of Chappe's: the length of its empty
     * body, {@code 0}, is not the length of the body a {@code GET} would get, which Chappe cannot know (RFC 9110 §8.6).
     * A body the handler gives still tells it (BUG-20261211-54).
     */
    @Test
    void aHeadWithNoBodyGetsNoContentLengthOfItsOwn() throws IOException {
        String empty = write(Response.builder().build(), true, HttpMethod.HEAD);
        String known = write(Response.builder().body(Body.of(HELLO)).build(), true, HttpMethod.HEAD);

        assertEquals(List.of(), fields(head(empty), "content-length"), empty);
        assertEquals(List.of("content-length: 5"), fields(head(known), "content-length"), known);
    }

    /**
     * A {@code 204} never carries {@code Content-Length}, and a {@code 304} only the one the application gives, the
     * length of the representation a {@code 200} would send (RFC 9110 §8.6). Both got {@code Content-Length: 0}, the
     * length of their empty body: the {@code 304} of a 3,300-byte file said {@code 0} (BUG-20261211-54).
     */
    @Test
    void aNoContentOrANotModifiedGetsNoContentLengthOfItsOwn() throws IOException {
        for (StatusCode status : new StatusCode[] {StatusCode.NO_CONTENT, StatusCode.NOT_MODIFIED}) {
            String wire = write(Response.builder().status(status).build(), true);

            assertEquals(List.of(), fields(head(wire), "content-length"), wire);
        }
        String noContent = write(
                Response.builder()
                        .status(StatusCode.NO_CONTENT)
                        .header("Content-Length", "12")
                        .build(),
                true);
        assertEquals(List.of(), fields(head(noContent), "content-length"), "a 204 never: " + noContent);
        String notModified = write(
                Response.builder()
                        .status(StatusCode.NOT_MODIFIED)
                        .header("Content-Length", "3300")
                        .build(),
                true);
        assertEquals(List.of("content-length: 3300"), fields(head(notModified), "content-length"), notModified);
    }

    /**
     * A body the application chunked itself is decoded and framed again by Chappe: the bytes after its last chunk
     * never reach the wire. Written as given, they were read by a client that pipelined a request as the response to it
     * (BUG-20261211-56).
     */
    @Test
    void aBodyTheApplicationChunkedEndsWithItsLastChunk() throws IOException {
        var response = Response.builder()
                .header("Transfer-Encoding", "chunked")
                .body(Body.of("5\r\nhello\r\n0\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nforged"
                        .getBytes(StandardCharsets.US_ASCII)))
                .build();

        String wire = write(response, false);

        assertEquals(List.of("transfer-encoding: chunked"), fields(head(wire), "transfer-encoding"), wire);
        assertTrue(wire.endsWith("\r\n\r\n5\r\nhello\r\n0\r\n\r\n"), wire);
        assertFalse(wire.contains("forged"), wire);
    }

    /** The trailers the application wrote after its last chunk are sent after Chappe's (BUG-20261211-56). */
    @Test
    void theTrailersOfABodyTheApplicationChunkedAreKept() throws IOException {
        var response = Response.builder()
                .header("Transfer-Encoding", "gzip, chunked")
                .body(Body.of("3;ext=1\r\nabc\r\n2\r\nde\r\n0\r\nX-Sum: 7\r\n\r\n".getBytes(StandardCharsets.US_ASCII)))
                .build();

        String wire = write(response, false);

        assertEquals(List.of("transfer-encoding: gzip, chunked"), fields(head(wire), "transfer-encoding"), wire);
        String body = wire.substring(wire.indexOf("\r\n\r\n") + 4);
        assertTrue(
                body.equals("3\r\nabc\r\n2\r\nde\r\n0\r\nX-Sum: 7\r\n\r\n")
                        || body.equals("5\r\nabcde\r\n0\r\nX-Sum: 7\r\n\r\n"),
                "framed again, the extension dropped: " + wire);
    }

    /**
     * A body the application says it chunked and did not is cut where its framing breaks: the write fails and the
     * connection ends, nothing of the unframed bytes is sent (BUG-20261211-56).
     */
    @Test
    void aBodyTheApplicationChunkedBadlyIsCut() {
        var out = new ByteArrayOutputStream();
        var response = Response.builder()
                .header("Transfer-Encoding", "chunked")
                .body(Body.of("5\r\nhello\r\nnot a chunk\r\n".getBytes(StandardCharsets.US_ASCII)))
                .build();

        assertThrows(IOException.class, () -> write(response, false, HttpMethod.GET, HttpVersion.HTTP_1_1, out));

        String wire = out.toString(StandardCharsets.US_ASCII);
        assertFalse(wire.contains("not a chunk"), wire);
        assertFalse(wire.endsWith("0\r\n\r\n"), "no last chunk: " + wire);
    }

    /**
     * A server must not send {@code Transfer-Encoding} to an HTTP/1.0 client (RFC 9112 §6.1), which does not decode it:
     * a body the application chunked is sent decoded, delimited by the end of the connection (BUG-20261211-57).
     */
    @Test
    void anHttp10ClientGetsABodyTheApplicationChunkedDecoded() throws IOException {
        var response = Response.builder()
                .header("Transfer-Encoding", "chunked")
                .body(Body.of("5\r\nhello\r\n0\r\nX-Sum: 7\r\n\r\n".getBytes(StandardCharsets.US_ASCII)))
                .build();

        String wire = write(response, false, HttpMethod.GET, HttpVersion.HTTP_1_0);

        List<String> head = head(wire);
        assertFalse(hasField(head, "transfer-encoding"), wire);
        assertFalse(hasField(head, "content-length"), wire);
        assertTrue(head.contains("connection: close"), wire);
        assertTrue(wire.endsWith("\r\n\r\nhello"), wire);
    }

    /**
     * A transfer coding other than {@code chunked} cannot be undone for an HTTP/1.0 client, nor named to it: the
     * response is refused before a byte is written, and the connection answers {@code 500} (BUG-20261211-57).
     */
    @Test
    void anHttp10ClientIsNeverSentACodingItCannotDecode() {
        var out = new ByteArrayOutputStream();
        var response = Response.builder()
                .header("Transfer-Encoding", "gzip")
                .body(Body.of("coded".getBytes(StandardCharsets.US_ASCII)))
                .build();

        assertThrows(
                InvalidResponseHeadException.class,
                () -> write(response, false, HttpMethod.GET, HttpVersion.HTTP_1_0, out));
        assertEquals(0, out.size());
    }

    /** A {@code HEAD} answer to an HTTP/1.0 client carries no {@code Transfer-Encoding} either (BUG-20261211-57). */
    @Test
    void aHeadAnswerToAnHttp10ClientHasNoTransferEncoding() throws IOException {
        var response = Response.builder().header("Transfer-Encoding", "gzip").build();

        String wire = write(response, false, HttpMethod.HEAD, HttpVersion.HTTP_1_0);

        assertFalse(hasField(head(wire), "transfer-encoding"), wire);
    }

    /**
     * On a connection that ends after the response, a body of unknown length goes out raw; a {@code Content-Length} of
     * the application next to it was sent as is, whatever the body held. It now bounds the body: no byte past it is
     * sent, and a body that ends short of it fails the write, the connection ending without the rest
     * (BUG-20261211-62).
     */
    @Test
    void aContentLengthOfTheApplicationBoundsABodyOfUnknownLengthOnAClosingConnection() throws IOException {
        var response = Response.builder()
                .header("Content-Length", "5")
                .body(Body.of(new ByteArrayInputStream("helloworld".getBytes(StandardCharsets.US_ASCII)), -1))
                .build();

        String wire = write(response, false);

        assertEquals(List.of("content-length: 5"), fields(head(wire), "content-length"), wire);
        assertTrue(wire.endsWith("\r\n\r\nhello"), wire);
    }

    /**
     * Short of the {@code Content-Length} it is sent under, while no byte of the response left the buffer: nothing is
     * written, and the connection answers {@code 500} instead.
     */
    @Test
    void aBodyOfUnknownLengthShortOfTheContentLengthOfTheApplicationFails() {
        var response = Response.builder()
                .header("Content-Length", "20")
                .body(Body.of(new ByteArrayInputStream(HELLO), -1))
                .build();
        var out = new ByteArrayOutputStream();

        assertThrows(
                InvalidResponseHeadException.class,
                () -> write(response, false, HttpMethod.GET, HttpVersion.HTTP_1_1, out));
        assertEquals(0, out.size(), "nothing of the response is sent");
    }

    /** A {@code Content-Length} of the application that names no length cannot bound the body: it is dropped. */
    @Test
    void aContentLengthOfTheApplicationThatIsNoLengthIsDroppedOnAClosingConnection() throws IOException {
        for (String declared : new String[] {"abc", "5, 6", "-1"}) {
            var response = Response.builder()
                    .header("Content-Length", declared)
                    .body(Body.of(new ByteArrayInputStream(HELLO), -1))
                    .build();

            String wire = write(response, false);

            assertEquals(List.of(), fields(head(wire), "content-length"), wire);
            assertTrue(wire.endsWith("\r\n\r\nhello"), wire);
        }
    }

    /**
     * A body of known length whose stream holds more bytes than that length sent them all under {@code Content-Length}
     * of the length: the client of a kept-alive connection read the rest as the next response. No byte past the length
     * is sent now; a stream that ends short of it fails the write, and the connection ends (BUG-20261211-63).
     */
    @Test
    void aBodyIsSentNoFurtherThanItsLength() throws IOException {
        byte[] longer = "helloworld".getBytes(StandardCharsets.US_ASCII);
        var plain = Response.builder()
                .header("X-A", "1")
                .body(Body.of(new ByteArrayInputStream(longer), 5))
                .build();
        var fastPath = Response.builder()
                .header("Content-Type", "text/plain; charset=utf-8")
                .body(Body.of(new ByteArrayInputStream(longer), 5))
                .build();

        for (Response response : List.of(plain, fastPath)) {
            String wire = write(response, true);

            assertEquals(List.of("content-length: 5"), fields(head(wire), "content-length"), wire);
            assertTrue(wire.endsWith("\r\n\r\nhello"), wire);
        }
    }

    /**
     * A body short of its length, whole in the write buffer: nothing of the response is sent, and the connection
     * answers {@code 500} instead. Sent as it was, a head and part of a body before the end of the connection.
     */
    @Test
    void aBodyShortOfItsLengthIsNotSentWhileNothingLeftTheBuffer() {
        var plain = Response.builder()
                .header("X-A", "1")
                .body(Body.of(new ByteArrayInputStream(HELLO), 10))
                .build();
        var fastPath = Response.builder()
                .header("Content-Type", "text/plain; charset=utf-8")
                .body(Body.of(new ByteArrayInputStream(HELLO), 10))
                .build();

        for (Response response : List.of(plain, fastPath)) {
            var out = new ByteArrayOutputStream();
            assertThrows(
                    InvalidResponseHeadException.class,
                    () -> write(response, true, HttpMethod.GET, HttpVersion.HTTP_1_1, out));
            assertEquals(0, out.size(), "nothing of the response is sent");
        }
    }

    /** Once part of the response went out, a body short of its length fails the write, and the connection ends. */
    @Test
    void aBodyShortOfItsLengthFailsOncePartOfItWentOut() {
        var response = Response.builder()
                .header("X-A", "1")
                .body(Body.of(new ByteArrayInputStream(new byte[40_000]), 80_000))
                .build();
        var out = new ByteArrayOutputStream();

        IOException failure =
                assertThrows(IOException.class, () -> write(response, true, HttpMethod.GET, HttpVersion.HTTP_1_1, out));
        assertTrue(out.size() > 0, "part of the response went out");
        assertNotNull(failure.getMessage());
    }

    private static List<String> fields(List<String> head, String name) {
        return head.stream().filter(l -> l.startsWith(name + ":")).toList();
    }

    private static String write(Response response, boolean keepAlive) throws IOException {
        return write(response, keepAlive, HttpMethod.GET);
    }

    private static String write(Response response, boolean keepAlive, HttpMethod method) throws IOException {
        return write(response, keepAlive, method, HttpVersion.HTTP_1_1);
    }

    private static String write(Response response, boolean keepAlive, HttpMethod method, HttpVersion version)
            throws IOException {
        var out = new ByteArrayOutputStream();
        write(response, keepAlive, method, version, out);
        return out.toString(StandardCharsets.US_ASCII);
    }

    private static void write(
            Response response, boolean keepAlive, HttpMethod method, HttpVersion version, ByteArrayOutputStream out)
            throws IOException {
        new HttpResponseWriter()
                .write(
                        response,
                        ByteBuffer.allocate(16 * 1024),
                        Channels.newChannel(out),
                        keepAlive,
                        method,
                        version,
                        Duration.ofSeconds(30));
    }

    /** The field lines of the head, lowercased. */
    private static List<String> head(String wire) {
        String head = wire.substring(0, wire.indexOf("\r\n\r\n"));
        var lines = new ArrayList<String>();
        for (String line : head.split("\r\n", -1)) lines.add(line.toLowerCase(Locale.ROOT));
        return lines.subList(1, lines.size());
    }

    private static boolean hasField(List<String> head, String name) {
        return head.stream().anyMatch(l -> l.startsWith(name + ":"));
    }
}
