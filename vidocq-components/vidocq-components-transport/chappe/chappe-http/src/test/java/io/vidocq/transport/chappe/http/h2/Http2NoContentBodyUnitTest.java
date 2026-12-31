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
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A response with no content over HTTP/2 (a {@code HEAD}, a {@code 204}, a {@code 304}) does not run or read its body,
 * as over HTTP/1.1: its stream ends with its head and the body is released at once. A body of unknown length that
 * answers {@link Body#endsTheExchange()} is the exception: it carries no byte but its end ends the exchange, and the
 * stream waits for it.
 */
@Timeout(60)
class Http2NoContentBodyUnitTest {

    private static byte[] head() {
        return headers(1, true, request("HEAD", "http", "localhost"));
    }

    /** A body of unknown length that notes whether it was read and released, and never ends. */
    private static final class EndlessBody implements Body {
        final AtomicBoolean opened = new AtomicBoolean();
        final AtomicBoolean released = new AtomicBoolean();

        @Override
        public long contentLength() {
            return -1;
        }

        @Override
        public InputStream asInputStream() {
            opened.set(true);
            return new InputStream() {
                @Override
                public int read() {
                    return 'x';
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    java.util.Arrays.fill(b, off, off + len, (byte) 'x');
                    return len;
                }
            };
        }

        @Override
        public Flow.Publisher<ByteBuffer> asPublisher() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void release() {
            released.set(true);
        }
    }

    private static Handler answering(Body body) {
        return _ -> Response.builder()
                .header("Content-Type", "text/plain")
                .body(body)
                .build();
    }

    private static boolean ended(List<Frame> frames) {
        return frames.stream().anyMatch(f -> f.streamId() == 1 && (f.flags() & FLAG_END_STREAM) != 0);
    }

    private static boolean carriesData(List<Frame> frames) {
        return frames.stream().anyMatch(f -> f.type() == TYPE_DATA && f.streamId() == 1);
    }

    /** A {@code HEAD} answered with a body that never ends: its head ends the stream, and nothing reads the body. */
    @Test
    void aHeadToAnEndlessBodyEndsWithItsHeadAndNeverReadsIt() {
        var body = new EndlessBody();
        var frames = exchange(answering(body), 1, head());

        assertEquals("200", status(frames, 1));
        Frame response = frames.stream()
                .filter(f -> f.type() == TYPE_HEADERS && f.streamId() == 1)
                .findFirst()
                .orElseThrow();
        assertNotEquals(0, response.flags() & FLAG_END_STREAM, "the head ends the stream: " + frames);
        assertFalse(carriesData(frames), "no DATA: " + frames);
        assertFalse(body.opened.get(), "the body was never read");
        assertTrue(body.released.get(), "the body is released");
    }

    /** The writer of {@code Body.ofOutputStream} runs when its stream is opened: a {@code HEAD} never opens it. */
    @Test
    void aHeadToAWriterBodyNeverRunsTheWriter() {
        var wrote = new AtomicInteger();
        var frames = exchange(
                answering(Body.ofOutputStream(out -> {
                    wrote.incrementAndGet();
                    try {
                        out.write(new byte[8192]);
                    } catch (java.io.IOException _) {
                        // the reader is gone
                    }
                })),
                1,
                head());

        assertEquals("200", status(frames, 1));
        assertTrue(ended(frames));
        assertFalse(carriesData(frames), "no DATA: " + frames);
        assertEquals(0, wrote.get(), "the writer never ran");
    }

    /** The same for a {@code 204} and a {@code 304}: their body is not read either. */
    @Test
    void aNoContentStatusToAnEndlessBodyNeverReadsIt() {
        for (var status : List.of(StatusCode.NO_CONTENT, StatusCode.NOT_MODIFIED)) {
            var body = new EndlessBody();
            Handler handler = _ -> Response.builder().status(status).body(body).build();
            var frames = exchange(handler, 1, headers(1, true, get()));

            assertEquals(String.valueOf(status.code()), status(frames, 1));
            assertTrue(ended(frames), status + ": " + frames);
            assertFalse(carriesData(frames), status + ": " + frames);
            assertFalse(body.opened.get(), status + ": the body was never read");
            assertTrue(body.released.get(), status + ": the body is released");
        }
    }

    /** A body that says its end is the end of the exchange is read to its end, and sends no byte. */
    @Test
    void aHeadToABodyThatEndsTheExchangeWaitsForItsEnd() {
        var read = new AtomicBoolean();
        Body holding = new Body() {
            @Override
            public long contentLength() {
                return -1;
            }

            @Override
            public boolean endsTheExchange() {
                return true;
            }

            @Override
            public InputStream asInputStream() {
                read.set(true);
                return new ByteArrayInputStream("held".getBytes(StandardCharsets.US_ASCII));
            }

            @Override
            public Flow.Publisher<ByteBuffer> asPublisher() {
                throw new UnsupportedOperationException();
            }
        };
        var frames = exchange(answering(holding), 1, head());

        assertEquals("200", status(frames, 1));
        assertTrue(read.get(), "the body is read to its end");
        assertFalse(
                carriesData(frames) && frames.stream().anyMatch(f -> f.type() == TYPE_DATA && f.length() > 0),
                "no byte of it is sent: " + frames);
        assertTrue(ended(frames));
    }

    /** A {@code GET} still gets the whole body. */
    @Test
    void aGetToAStreamedBodyIsStillServed() {
        var frames = exchange(
                answering(Body.of(new ByteArrayInputStream("hello".getBytes(StandardCharsets.US_ASCII)))),
                1,
                headers(1, true, get()));

        assertEquals(
                5,
                frames.stream()
                        .filter(f -> f.type() == TYPE_DATA && f.streamId() == 1)
                        .mapToInt(Frame::length)
                        .sum());
    }
}
