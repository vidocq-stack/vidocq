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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.junit.jupiter.api.Test;

/**
 * After a handler, the connection drains what is left of the request body before the next
 * request. The drain allocated a 4 KB buffer for every request with a body, also when the handler
 * had read it to its end, which is the usual case (a JSON entity bound by the application).
 */
class BodyDrainTest {

    private static final String JSON = "{\"title\":\"buy milk\",\"completed\":false}";

    @Test
    void aBodyReadToItsEndIsDrainedWithoutABuffer() throws IOException {
        RequestBodyInputStream body = body(JSON);
        assertEquals(JSON, new String(body.readAllBytes(), StandardCharsets.US_ASCII));
        assertTrue(HttpBodyReader.drain(body, 1 << 20));
        long perCall = bytesPerCall(() -> {
            try {
                HttpBodyReader.drain(body, 1 << 20);
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        assertTrue(perCall < 64, "draining a body read to its end allocates " + perCall + " bytes per call");
    }

    @Test
    void aBodyLeftUnreadIsStillDrained() throws IOException {
        RequestBodyInputStream body = body("x".repeat(10_000));
        assertTrue(HttpBodyReader.drain(body, 1 << 20));
        assertEquals(-1, body.read());
    }

    @Test
    void aBodyLongerThanTheBudgetIsStillReported() throws IOException {
        assertFalse(HttpBodyReader.drain(body("x".repeat(100)), 10));
        assertFalse(HttpBodyReader.drain(body("x"), 0));
        assertTrue(HttpBodyReader.drain(body("xyz"), 3));
    }

    /**
     * BUG-20261204-05: the drain reads what is left of the body from the channel it is given, whose reads are bounded
     * as a whole, never again from the channel the handler read from; bytes already buffered come first.
     */
    @Test
    void theRestOfABodyIsReadFromTheChannelGivenForTheDrain() throws IOException {
        var fixed = HttpBodyReader.fixedLength(ByteBuffer.wrap("ab".getBytes(StandardCharsets.US_ASCII)), unused(), 5);
        fixed.readRestFrom(new SlicedChannel("cde", 1));
        assertTrue(HttpBodyReader.drain(fixed, 1 << 20));

        assertChunkedRestDrainedFromItsOwnChannel(null);
    }

    /**
     * BUG-20261205-85: the drain of a body the handler left unread frames it as strictly as a read does. A byte other
     * than CRLF after a chunk's data fails the drain, and the connection closes instead of parsing what follows as
     * the next request.
     */
    @Test
    void aDrainFailsOnFramingThatIsNotRfc9112() {
        for (String wire : new String[] {
            "1\r\nxZ0\r\n\r\nGET / HTTP/1.1\r\n\r\n",
            "1\nx\n0\n\nGET / HTTP/1.1\r\n\r\n",
            "0\r\nX: 1\r\n",
            "0\r\nGET / HTTP/1.1\r\n\r\n",
            // BUG-20261205-84: the trailer section of a drained body is bounded as when the handler reads it
            "0\r\n" + "X: 1\r\n".repeat(101) + "\r\n",
            "0\r\nX: " + "a".repeat(5000) + "\r\nY: " + "a".repeat(5000) + "\r\n\r\n"
        }) {
            var chunked = new ChunkedInputStream(
                    ByteBuffer.allocate(64).flip(), new SlicedChannel(wire, 3), null, null, Long.MAX_VALUE);
            assertThrows(IOException.class, () -> HttpBodyReader.drain(chunked, 1 << 20), wire);
            assertTrue(chunked.failed(), wire);
        }
    }

    /**
     * A chunked body whose framing the handler read through a framing channel, as the connection builds it: the
     * drain reads the framing that is left from its own channel too, never from the framing channel, whose deadline
     * would start again at each element.
     */
    @Test
    void theDrainReadsTheFramingLeftFromItsOwnChannel() throws IOException {
        var watchdog = new ConnectionWatchdog(() -> {});
        try {
            assertChunkedRestDrainedFromItsOwnChannel(
                    TimedReadChannel.total(unused(), watchdog, Duration.ofSeconds(5), "Chunked request body framing"));
        } finally {
            watchdog.stop();
        }
    }

    /** A chunked body the handler read one byte of, through {@code framing}, then drained from a channel of its own. */
    private static void assertChunkedRestDrainedFromItsOwnChannel(TimedReadChannel framing) throws IOException {
        var chunked = new ChunkedInputStream(
                ByteBuffer.wrap("3\r\nab".getBytes(StandardCharsets.US_ASCII)),
                unused(),
                framing,
                null,
                Long.MAX_VALUE);
        assertEquals('a', chunked.read());
        chunked.readRestFrom(new SlicedChannel("c\r\n2;x\r\nde\r\n0\r\nT: v\r\n\r\n", 1));
        assertTrue(HttpBodyReader.drain(chunked, 1 << 20));
        assertFalse(chunked.failed());
    }

    /** A channel the body must no longer read from. */
    private static ReadableByteChannel unused() {
        return new ReadableByteChannel() {
            @Override
            public int read(ByteBuffer dst) {
                throw new AssertionError("read from the handler's channel during the drain");
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
    }

    /** A fixed-length body whose bytes all came with the request head, as a small JSON body does. */
    private static RequestBodyInputStream body(String content) {
        byte[] bytes = content.getBytes(StandardCharsets.US_ASCII);
        return HttpBodyReader.fixedLength(ByteBuffer.wrap(bytes), new SlicedChannel("", 1), bytes.length);
    }

    /** Mean bytes the current thread allocates per call, after a warm-up. HotSpot accounts them
     *  exactly; {@code com.sun.management} is reached through reflection because the module
     *  under test reads neither {@code java.management} nor {@code jdk.management}. */
    private static long bytesPerCall(Runnable call) {
        try {
            Object threads = Class.forName("java.lang.management.ManagementFactory")
                    .getMethod("getThreadMXBean")
                    .invoke(null);
            Method allocated =
                    Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes");
            for (int i = 0; i < 2_000; i++) call.run();
            long before = (Long) allocated.invoke(threads);
            for (int i = 0; i < 10_000; i++) call.run();
            return ((Long) allocated.invoke(threads) - before) / 10_000;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("com.sun.management.ThreadMXBean is not available", e);
        }
    }
}
