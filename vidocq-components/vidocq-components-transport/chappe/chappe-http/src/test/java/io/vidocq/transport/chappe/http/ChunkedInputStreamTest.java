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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.RequestBodyTooLargeException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The chunked transfer coding decoder (RFC 9112 §7.1), over one read and byte by byte. */
class ChunkedInputStreamTest {

    private final AtomicReference<Headers> trailers = new AtomicReference<>();

    @Test
    void returnsTheDataOfOneChunkPerArrayRead() throws IOException {
        var in = stream("3\r\nabc\r\n5;ext=1\r\ndefgh\r\n0\r\n\r\n", 4096, Long.MAX_VALUE);
        var b = new byte[100];

        assertEquals(3, in.read(b, 0, 100));
        assertEquals("abc", new String(b, 0, 3, StandardCharsets.ISO_8859_1));
        assertEquals(5, in.read(b, 10, 100 - 10));
        assertEquals("defgh", new String(b, 10, 5, StandardCharsets.ISO_8859_1));
        assertEquals(-1, in.read(b, 0, 100));
        assertEquals(-1, in.read(b, 0, 100));
    }

    @Test
    void returnsWhatTheBufferHoldsOfAChunkAndAtMostTheLengthAsked() throws IOException {
        var in = stream("A\r\n0123456789\r\n0\r\n\r\n", 6, Long.MAX_VALUE);
        var b = new byte[10];

        assertEquals(0, in.read(b, 0, 0));
        assertEquals(1, in.read(b, 0, 1), "the length asked bounds the read");
        assertEquals(2, in.read(b, 1, 9), "the rest of the first channel read");
        assertEquals(6, in.read(b, 3, 7));
        assertEquals(1, in.read(b, 9, 1));
        assertEquals("0123456789", new String(b, StandardCharsets.ISO_8859_1));
        assertEquals(-1, in.read(b, 0, 10));
    }

    @ParameterizedTest
    @MethodSource("bodies")
    void decodesTheBodyOverEveryReadSize(String wire, String body) throws IOException {
        for (int sliceSize : new int[] {1, 3, 4096}) {
            assertEquals(body, readAllByArrays(stream(wire, sliceSize, Long.MAX_VALUE)), "array reads");
            assertEquals(body, readAllByBytes(stream(wire, sliceSize, Long.MAX_VALUE)), "single-byte reads");
        }
    }

    static Stream<Arguments> bodies() {
        return Stream.of(
                Arguments.of("3\r\nabc\r\n0\r\n\r\n", "abc"),
                Arguments.of("3;name=value;x\r\nabc\r\n0;last\r\n\r\n", "abc"),
                Arguments.of("a\r\n0123456789\r\nB\r\nabcdefghijk\r\n0\r\n\r\n", "0123456789abcdefghijk"),
                Arguments.of("003\r\nabc\r\n000\r\n\r\n", "abc"),
                // RFC 9112 §7.1.1: BWS around ';' and '=', a value that is a token or a quoted string
                Arguments.of("3 ;\ta = b ; c=\"q \\\"\\\\;\"\r\nabc\r\n0\r\n\r\n", "abc"),
                Arguments.of("3 ; a = \"x;y\" ;b\r\nabc\r\n0;c=\"\"\r\n\r\n", "abc"),
                Arguments.of("0\r\n\r\n", ""));
    }

    @Test
    void deliversTheTrailerFieldsWithoutTheirOptionalWhitespace() throws IOException {
        var in = stream(
                "1\r\nx\r\n0\r\nX-A: 1\r\nX-B: \t two \t\r\nX-C:\r\nX-D:a\tb\u00e9\r\nX-A:2\r\n\r\n",
                1,
                Long.MAX_VALUE);

        assertEquals("x", readAllByArrays(in));
        var fields = trailers.get();
        assertEquals(5, fields.size());
        assertEquals(java.util.List.of("1", "2"), fields.all("X-A"));
        assertEquals("two", fields.firstOrNull("X-B"));
        assertEquals("", fields.firstOrNull("X-C"));
        assertEquals("a\tb\u00e9", fields.firstOrNull("X-D"));
    }

    /**
     * BUG-20261205-85: a field that frames, routes or controls the connection belongs to the header section (RFC 9110
     * §6.5.1). Sent as a trailer it is read, counted, and dropped: {@code Request.trailers()} never holds it, so
     * nothing can merge it into the headers.
     */
    @Test
    void dropsTheTrailerFieldsThatOnlyTheHeaderSectionMayCarry() throws IOException {
        String wire = """
                0\r\n\
                Content-Length: 5\r\n\
                transfer-encoding: chunked\r\n\
                Host: other\r\n\
                Connection: close\r\n\
                Keep-Alive: 5\r\n\
                Proxy-Connection: close\r\n\
                TE: trailers\r\n\
                Trailer: X-A\r\n\
                Upgrade: h2c\r\n\
                X-A: 1\r\n\
                \r\n\
                """;
        var in = stream(wire, 3, Long.MAX_VALUE);

        assertEquals("", readAllByArrays(in));
        assertEquals(1, trailers.get().size());
        assertEquals("1", trailers.get().firstOrNull("X-A"));
    }

    @Test
    void deliversNoTrailersWhenEveryOneIsDropped() throws IOException {
        assertEquals("", readAllByArrays(stream("0\r\nContent-Length: 5\r\n\r\n", 4096, Long.MAX_VALUE)));
        assertNull(trailers.get());
    }

    /**
     * BUG-20261205-84: the trailer section is bounded as a request head is, by its size and by its number of fields,
     * whatever {@code maxRequestSize} allows; dropped fields count too.
     */
    @Test
    void boundsTheTrailerSectionByItsSizeAndItsFieldCount() throws IOException {
        String hundred = "X: 1\r\n".repeat(100);
        assertEquals("", readAllByArrays(stream("0\r\n" + hundred + "\r\n", 4096, Long.MAX_VALUE, 1024)));
        assertEquals(100, trailers.get().size());

        var tooMany = assertThrows(
                IOException.class,
                () -> readAllByArrays(stream("0\r\n" + hundred + "Host: x\r\n\r\n", 4096, Long.MAX_VALUE, 1024)));
        assertEquals("Too many trailer fields (max 100)", tooMany.getMessage());

        String fits = "X: " + "a".repeat(57) + "\r\n\r\n"; // 64 bytes, the final CRLF included
        assertEquals("", readAllByArrays(stream("0\r\n" + fits, 1, Long.MAX_VALUE, 64)));
        var tooLong = assertThrows(
                IOException.class,
                () -> readAllByArrays(stream("0\r\nX: " + "a".repeat(58) + "\r\n\r\n", 1, Long.MAX_VALUE, 64)));
        assertEquals("Trailer section exceeds 64 bytes", tooLong.getMessage());
    }

    @Test
    void deliversNoTrailersWhenThereAreNone() throws IOException {
        assertEquals("ab", readAllByArrays(stream("2\r\nab\r\n0\r\n\r\n", 1, Long.MAX_VALUE)));
        assertNull(trailers.get());
    }

    @ParameterizedTest
    @MethodSource("brokenBodies")
    void failsOnABrokenBodyAndKeepsFailing(String wire, Class<? extends IOException> failure, String message) {
        var in = stream(wire, 2, Long.MAX_VALUE);

        var first = assertThrows(failure, () -> readAllByArrays(in));
        assertEquals(message, first.getMessage());
        var again = assertThrows(IOException.class, in::read);
        assertEquals(first, again);
    }

    static Stream<Arguments> brokenBodies() {
        return Stream.of(
                Arguments.of("\r\nabc", IOException.class, "Empty chunk size"),
                Arguments.of("3G\r\nabc", IOException.class, "Invalid hex digit in chunk size: G"),
                Arguments.of("10000000000000000\r\n", IOException.class, "Chunk size overflow"),
                Arguments.of("3", EOFException.class, "Unexpected end of chunked stream"),
                Arguments.of("5\r\nab", EOFException.class, "Unexpected end of chunked stream inside a chunk"));
    }

    /**
     * BUG-20261205-85: RFC 9112 §7.1 frames a chunked body with CRLF alone. A decoder that ends a line at a bare LF,
     * skips a bare CR, takes any byte for the CRLF after a chunk's data, reads an extension with no size as the last
     * chunk, or counts a body cut short in its trailers as complete, can find another message boundary than a front
     * proxy that parses strictly, and read the rest of one request as the next one (request smuggling).
     */
    @ParameterizedTest
    @MethodSource("bodiesFramedOtherwiseThanByRfc9112")
    void refusesABodyNotFramedAsRfc9112Says(String wire, Class<? extends IOException> failure, String message) {
        for (int sliceSize : new int[] {1, 2, 4096}) {
            var byArrays = assertThrows(failure, () -> readAllByArrays(stream(wire, sliceSize, Long.MAX_VALUE)));
            assertEquals(message, byArrays.getMessage(), "array reads of " + sliceSize);
            var byBytes = assertThrows(failure, () -> readAllByBytes(stream(wire, sliceSize, Long.MAX_VALUE)));
            assertEquals(message, byBytes.getMessage(), "single-byte reads of " + sliceSize);
        }
        assertNull(trailers.get(), "no trailers delivered from a broken body");
    }

    static Stream<Arguments> bodiesFramedOtherwiseThanByRfc9112() {
        String afterData = "Chunk data not followed by CRLF";
        String lineEnd = "Chunked body line not ended by CRLF";
        String extension = "Invalid chunk extension";
        String eof = "Unexpected end of chunked stream";
        String trailer = "Invalid trailer field";
        return Stream.of(
                // the line end after a chunk's data
                Arguments.of("1\r\nxZ0\r\n\r\n", IOException.class, afterData),
                Arguments.of("1\r\nx\n0\r\n\r\n", IOException.class, afterData),
                Arguments.of("1\r\nx\r0\r\n\r\n", IOException.class, afterData),
                Arguments.of("1\r\nx\r\r\n0\r\n\r\n", IOException.class, afterData),
                Arguments.of("1\r\nx", EOFException.class, eof),
                Arguments.of("1\r\nx\r", EOFException.class, eof),
                // the chunk-size line
                Arguments.of("1\nx\r\n0\r\n\r\n", IOException.class, lineEnd),
                Arguments.of("1\r5\r\n" + "x".repeat(0x15) + "\r\n0\r\n\r\n", IOException.class, lineEnd),
                Arguments.of("1\r\rx\r\n0\r\n\r\n", IOException.class, lineEnd),
                Arguments.of(";x\r\n\r\n", IOException.class, "Empty chunk size"),
                Arguments.of(" 1\r\nx\r\n0\r\n\r\n", IOException.class, "Empty chunk size"),
                Arguments.of("1 \r\nx\r\n0\r\n\r\n", IOException.class, extension),
                Arguments.of("1 1\r\nx\r\n0\r\n\r\n", IOException.class, extension),
                // chunk extensions
                Arguments.of("1;a\nx\r\n0\r\n\r\n", IOException.class, lineEnd),
                Arguments.of("1;a\rb\r\nx\r\n0\r\n\r\n", IOException.class, lineEnd),
                Arguments.of("1;\r\nx\r\n0\r\n\r\n", IOException.class, extension),
                Arguments.of("1;a=\r\nx\r\n0\r\n\r\n", IOException.class, extension),
                Arguments.of("1;a=b c\r\nx\r\n0\r\n\r\n", IOException.class, extension),
                Arguments.of("1;a=\"b\r\nx\r\n0\r\n\r\n", IOException.class, extension),
                Arguments.of("1;a=\"b\"c\r\nx\r\n0\r\n\r\n", IOException.class, extension),
                Arguments.of("1;a=\"\\\r\nx\r\n0\r\n\r\n", IOException.class, extension),
                Arguments.of("1;a=\"\u0001\"\r\nx\r\n0\r\n\r\n", IOException.class, extension),
                Arguments.of("1;a\u0000\r\nx\r\n0\r\n\r\n", IOException.class, extension),
                Arguments.of("1;a,b\r\nx\r\n0\r\n\r\n", IOException.class, extension),
                Arguments.of("0;x", EOFException.class, eof),
                Arguments.of("0;x\r", EOFException.class, eof),
                // the trailer section
                Arguments.of("0\r\nX-A: 1\n\r\n", IOException.class, lineEnd),
                Arguments.of("0\r\nX-A: 1\r\r\n\r\n", IOException.class, lineEnd),
                Arguments.of("0\r\nX-A: 1\rX-B: 2\r\n\r\n", IOException.class, lineEnd),
                Arguments.of("0\r\n\n", IOException.class, lineEnd),
                Arguments.of("0\r\n\rX", IOException.class, lineEnd),
                Arguments.of("0\r\n", EOFException.class, eof),
                Arguments.of("0\r\n\r", EOFException.class, eof),
                Arguments.of("0\r\nX-A: 1\r\nX-B: 2", EOFException.class, eof),
                Arguments.of("0\r\nX-A: 1\r\n", EOFException.class, eof),
                // trailer field lines: field-name ":" OWS field-value OWS, nothing else (RFC 9112 §5)
                Arguments.of("0\r\nGET /x HTTP/1.1\r\n\r\n", IOException.class, trailer),
                Arguments.of("0\r\n \r\n\r\n", IOException.class, trailer),
                Arguments.of("0\r\n\t\r\n\r\n", IOException.class, trailer),
                Arguments.of("0\r\nX-A: 1\r\n folded\r\n\r\n", IOException.class, trailer),
                Arguments.of("0\r\nX-A : 1\r\n\r\n", IOException.class, trailer),
                Arguments.of("0\r\n X-A: 1\r\n\r\n", IOException.class, trailer),
                Arguments.of("0\r\n: v\r\n\r\n", IOException.class, trailer),
                Arguments.of("0\r\nX(A): 1\r\n\r\n", IOException.class, trailer),
                Arguments.of("0\r\nX-A: a\u0000b\r\n\r\n", IOException.class, trailer),
                Arguments.of("0\r\nX-A: a\u007fb\r\n\r\n", IOException.class, trailer),
                Arguments.of("0\r\nX-A: \u001b\r\n\r\n", IOException.class, trailer));
    }

    @Test
    void refusesAChunkTakingTheBodyPastItsCapBeforeReadingIt() {
        var in = stream("4\r\nabcd\r\n0\r\n\r\n", 4096, 6);
        var b = new byte[64];

        assertThrows(RequestBodyTooLargeException.class, () -> in.read(b, 0, b.length));
    }

    private ChunkedInputStream stream(String wire, int sliceSize, long maxBodySize) {
        var buffer = ByteBuffer.allocate(4096).flip();
        return new ChunkedInputStream(buffer, new SlicedChannel(wire, sliceSize), trailers::set, maxBodySize);
    }

    private ChunkedInputStream stream(String wire, int sliceSize, long maxBodySize, int maxTrailerSectionSize) {
        var buffer = ByteBuffer.allocate(4096).flip();
        return new ChunkedInputStream(
                buffer, new SlicedChannel(wire, sliceSize), null, trailers::set, maxBodySize, maxTrailerSectionSize);
    }

    private static String readAllByArrays(ChunkedInputStream in) throws IOException {
        var out = new ByteArrayOutputStream();
        var b = new byte[4];
        int n;
        while ((n = in.read(b, 0, b.length)) != -1) {
            out.write(b, 0, n);
        }
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    private static String readAllByBytes(ChunkedInputStream in) throws IOException {
        var out = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            out.write(c);
        }
        assertArrayEquals(new byte[0], in.readNBytes(1));
        return out.toString(StandardCharsets.ISO_8859_1);
    }
}
