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
package io.vidocq.transport.chappe.http.h2;

import static io.vidocq.transport.chappe.testsupport.h2.H2Wire.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The {@code content-length} of an HTTP/2 response is the length of its DATA, or the response is malformed (RFC 9113
 * §8.1.1): a client may reset the stream, and a proxy that converts it to HTTP/1.1 cut or passed the body by the
 * header (BUG-20261211-55). A response that has no content (a {@code HEAD}, a {@code 204}, a {@code 304}) sends no
 * DATA (BUG-20261211-64).
 */
@Timeout(60)
class Http2ResponseContentLengthUnitTest {

    private static final String CONTENT_LENGTH = "content-length";
    private static final byte[] HELLO_WORLD = "helloworld".getBytes(StandardCharsets.US_ASCII);

    /** A response with these {@code Content-Length} values, if any, and {@code body}. */
    private static Handler answering(Body body, String... contentLengths) {
        return _ -> {
            var response = Response.builder();
            for (String value : contentLengths) response.header("Content-Length", value);
            return response.body(body).build();
        };
    }

    private static Body unknownLength(String text) {
        return Body.of(new ByteArrayInputStream(text.getBytes(StandardCharsets.US_ASCII)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"5", "20", "abc", "10, 10"})
    void aContentLengthThatIsNotTheBodyLengthIsReplacedByIt(String declared) {
        var frames = exchange(answering(Body.of(HELLO_WORLD), declared), 1, headers(1, true, get()));

        assertEquals("10", responseHeaders(frames).get(CONTENT_LENGTH));
        assertServed(frames, 10);
    }

    @Test
    void aContentLengthThatIsTheBodyLengthIsKept() {
        var frames = exchange(answering(Body.of(HELLO_WORLD), "10"), 1, headers(1, true, get()));

        assertEquals("10", responseHeaders(frames).get(CONTENT_LENGTH));
        assertServed(frames, 10);
    }

    @Test
    void aBodyOfUnknownLengthThatIsItsContentLengthIsServed() {
        var frames = exchange(answering(unknownLength("hello"), "5"), 1, headers(1, true, get()));

        assertEquals("5", responseHeaders(frames).get(CONTENT_LENGTH));
        assertServed(frames, 5);
    }

    /** No DATA past the declared length goes out: the stream is reset, the response malformed otherwise. */
    @Test
    void aBodyOfUnknownLengthLongerThanItsContentLengthResetsTheStream() {
        var frames = exchange(answering(unknownLength("helloworld"), "5"), 1, headers(1, true, get()));

        assertReset(frames);
        assertTrue(dataBytes(frames) <= 5, "no byte past the content-length: " + dataBytes(frames));
    }

    @Test
    void aBodyOfUnknownLengthShortOfItsContentLengthResetsTheStream() {
        var frames = exchange(answering(unknownLength("hello"), "20"), 1, headers(1, true, get()));

        assertReset(frames);
    }

    /** A value that names no length cannot be checked against the DATA: it is dropped. */
    @Test
    void aContentLengthThatIsNoLengthIsDroppedForABodyOfUnknownLength() {
        var frames = exchange(answering(unknownLength("hello"), "abc"), 1, headers(1, true, get()));

        assertNull(responseHeaders(frames).get(CONTENT_LENGTH));
        assertServed(frames, 5);
    }

    /** A body of known length whose stream is longer is cut at its length, which the header names. */
    @Test
    void aBodyLongerThanItsKnownLengthIsCutAtIt() {
        var frames =
                exchange(answering(Body.of(new ByteArrayInputStream(HELLO_WORLD), 5), "5"), 1, headers(1, true, get()));

        assertEquals("5", responseHeaders(frames).get(CONTENT_LENGTH));
        assertServed(frames, 5);
    }

    /**
     * A {@code HEAD} answered with the body of a {@code GET}, as the router does for a {@code GET} route, sends no
     * DATA, and keeps the {@code content-length} of the application, which names the body a {@code GET} gets.
     */
    @Test
    void aHeadSendsNoData() {
        var frames = exchange(
                answering(Body.of(HELLO_WORLD), "10"), 1, headers(1, true, request("HEAD", "http", "localhost")));

        assertEquals("10", responseHeaders(frames).get(CONTENT_LENGTH));
        assertServed(frames, 0);
    }

    @Test
    void aNotModifiedSendsNoDataAndKeepsItsContentLength() {
        Handler notModified = _ -> Response.builder()
                .status(StatusCode.NOT_MODIFIED)
                .header("Content-Length", "3300")
                .body(Body.of(HELLO_WORLD))
                .build();
        var frames = exchange(notModified, 1, headers(1, true, get()));

        assertEquals("3300", responseHeaders(frames).get(CONTENT_LENGTH));
        assertServed(frames, 0);
    }

    /** A {@code 204} never carries {@code content-length} (RFC 9110 §8.6). */
    @Test
    void aNoContentSendsNeitherDataNorContentLength() {
        Handler noContent = _ -> Response.builder()
                .status(StatusCode.NO_CONTENT)
                .header("Content-Length", "12")
                .build();
        var frames = exchange(noContent, 1, headers(1, true, get()));

        assertNull(responseHeaders(frames).get(CONTENT_LENGTH));
        assertServed(frames, 0);
    }

    private static Map<String, String> responseHeaders(List<Frame> frames) {
        for (Frame f : frames) {
            if (f.type() == TYPE_HEADERS && f.streamId() == 1 && f.headers().containsKey(":status")) {
                return f.headers();
            }
        }
        throw new AssertionError("no response on stream 1: " + frames);
    }

    private static long dataBytes(List<Frame> frames) {
        return frames.stream()
                .filter(f -> f.type() == TYPE_DATA && f.streamId() == 1)
                .mapToLong(Frame::length)
                .sum();
    }

    /** The response on stream 1 ended with END_STREAM after {@code bytes} of DATA, and the stream was not reset. */
    private static void assertServed(List<Frame> frames, long bytes) {
        assertEquals(bytes, dataBytes(frames), frames.toString());
        assertTrue(
                frames.stream().anyMatch(f -> f.streamId() == 1 && (f.flags() & FLAG_END_STREAM) != 0),
                "END_STREAM: " + frames);
        assertTrue(
                frames.stream().noneMatch(f -> f.type() == TYPE_RST_STREAM && f.streamId() == 1),
                "no reset: " + frames);
    }

    /** Stream 1 was reset with INTERNAL_ERROR, and none of its frames carried END_STREAM. */
    private static void assertReset(List<Frame> frames) {
        Frame reset = frames.stream()
                .filter(f -> f.type() == TYPE_RST_STREAM && f.streamId() == 1)
                .findFirst()
                .orElseThrow(() -> new AssertionError("stream 1 is reset: " + frames));
        assertEquals(Http2ErrorCode.INTERNAL_ERROR.code(), reset.errorCode());
        assertTrue(
                frames.stream()
                        .noneMatch(f ->
                                f.streamId() == 1 && f.type() != TYPE_RST_STREAM && (f.flags() & FLAG_END_STREAM) != 0),
                "the response never ends as if whole: " + frames);
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }
}
