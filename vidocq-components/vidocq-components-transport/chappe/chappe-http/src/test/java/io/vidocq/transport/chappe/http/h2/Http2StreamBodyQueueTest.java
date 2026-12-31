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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;

import io.vidocq.transport.chappe.api.RequestBodyTooLargeException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The queue an HTTP/2 stream buffers its request body in: what it holds is bounded by the stream window in bytes and
 * in entries (BUG-20261210-92), one reader sees every byte whoever asked for the body first (BUG-20261210-93), and a
 * rejected body holds nothing (BUG-20261210-94).
 */
@Timeout(30)
class Http2StreamBodyQueueTest {

    private static final int WINDOW = 65_535;

    private final LinkedBlockingQueue<ByteBuffer> queue = new LinkedBlockingQueue<>();
    private final Http2Stream stream = new Http2Stream(1, WINDOW, WINDOW, null, _ -> {}, queue);

    /** A window of 1-byte DATA frames nobody reads: a few buffers, not one per frame. */
    @Test
    void oneByteFramesNobodyReadsTakeAFewEntries() throws IOException {
        for (int i = 0; i < WINDOW; i++) stream.offerData(ByteBuffer.wrap(new byte[] {(byte) i}));

        assertTrue(queue.size() <= 32, "entries queued for a window of 1-byte frames: " + queue.size());
        long held = queue.stream().mapToLong(ByteBuffer::capacity).sum();
        assertTrue(held <= 2L * WINDOW, "bytes held for a window of 1-byte frames: " + held);

        stream.signalEndStream();
        byte[] body = stream.createBody().asInputStream().readAllBytes();
        assertEquals(WINDOW, body.length);
        for (int i = 0; i < WINDOW; i++) assertEquals((byte) i, body[i], "byte " + i);
    }

    /** Frames of mixed sizes, read while they arrive, come out whole and in order. */
    @Test
    void framesReadWhileTheyArriveKeepTheirOrder() throws Exception {
        var expected = new java.io.ByteArrayOutputStream();
        var reader = new java.util.concurrent.CompletableFuture<byte[]>();
        Thread.startVirtualThread(() -> {
            try (InputStream in = stream.createBody().asInputStream()) {
                reader.complete(in.readAllBytes());
            } catch (IOException e) {
                reader.completeExceptionally(e);
            }
        });
        int next = 0;
        for (int i = 0; i < 2_000; i++) {
            byte[] frame = new byte[1 + (i * 37) % 9_000];
            for (int j = 0; j < frame.length; j++) frame[j] = (byte) next++;
            expected.writeBytes(frame);
            stream.offerData(ByteBuffer.wrap(frame));
        }
        stream.signalEndStream();

        assertArrayEquals(expected.toByteArray(), reader.get());
    }

    /** offerData copies what it is given: the caller may reuse its buffer. */
    @Test
    void offeredBytesAreCopied() throws IOException {
        byte[] frame = "abc".getBytes(StandardCharsets.US_ASCII);
        stream.offerData(ByteBuffer.wrap(frame));
        frame[0] = 'z';
        stream.signalEndStream();

        assertEquals("abc", new String(stream.createBody().asInputStream().readAllBytes(), StandardCharsets.US_ASCII));
    }

    /**
     * A filter reads the start of the body through {@code request.body()}, then the router hands the stream to a gRPC
     * call, which asks for the body again: it reads on from where the first read stopped, without losing the bytes the
     * first reader had buffered.
     */
    @Test
    void aSecondReaderOfTheBodyReadsOnWhereTheFirstStopped() throws IOException {
        stream.offerData(ByteBuffer.wrap("ab".getBytes(StandardCharsets.US_ASCII)));
        stream.offerData(ByteBuffer.wrap("cd".getBytes(StandardCharsets.US_ASCII)));
        stream.signalEndStream();

        InputStream first = stream.createBody().asInputStream();
        assertEquals('a', first.read());
        InputStream second = stream.createBody().asInputStream();

        assertEquals("bcd", new String(second.readAllBytes(), StandardCharsets.US_ASCII));
    }

    /**
     * The response rejects the body between the two steps of the connection thread's limit check: the frame that
     * passed the limit is dropped, not queued behind the cleared queue.
     */
    @Test
    void aFrameOfferedAfterTheBodyWasRejectedIsDropped() {
        stream.bodyLimit(1);
        stream.offerData(ByteBuffer.wrap(new byte[] {1}));
        assertTrue(stream.exceedsBodyLimit(2));
        assertFalse(stream.passBodyLimit(), "the response has not started");

        assertTrue(stream.rejectBody(), "the response rejects the body");
        stream.offerData(ByteBuffer.wrap(new byte[] {2, 3}));

        assertTrue(queue.stream().noneMatch(ByteBuffer::hasRemaining), "no body byte stays queued");
        assertThrows(
                RequestBodyTooLargeException.class,
                () -> stream.createBody().asInputStream().read());
    }

    /** A frame queued before the rejection is not appended to after it either. */
    @Test
    void aBufferQueuedBeforeTheRejectionGrowsNoMore() {
        stream.offerData(ByteBuffer.wrap(new byte[] {1}));
        stream.offerData(ByteBuffer.wrap(new byte[] {2}));
        stream.bodyLimit(1);
        assertTrue(stream.exceedsBodyLimit(2));
        assertFalse(stream.passBodyLimit());
        assertTrue(stream.rejectBody());

        stream.offerData(ByteBuffer.wrap(new byte[] {3}));

        assertTrue(queue.stream().noneMatch(ByteBuffer::hasRemaining), "no body byte stays queued");
    }

    /** An empty buffer offered wakes a reader up as before and carries no byte. */
    @Test
    void anEmptyOfferIsQueuedAsIs() throws IOException {
        stream.offerData(ByteBuffer.allocate(0));
        stream.offerData(ByteBuffer.wrap(new byte[] {7}));
        stream.signalEndStream();

        assertArrayEquals(new byte[] {7}, stream.createBody().asInputStream().readAllBytes());
    }
}
