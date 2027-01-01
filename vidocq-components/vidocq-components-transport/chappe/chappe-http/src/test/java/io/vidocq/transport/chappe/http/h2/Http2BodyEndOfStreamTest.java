/*
 * Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
 *
 * SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
 */
package io.vidocq.transport.chappe.http.h2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The end of an HTTP/2 request body: DATA still queued is read before the body ends, whatever the connection thread
 * does between two steps of the reader.
 */
@Timeout(10)
class Http2BodyEndOfStreamTest {

    /** A body queue in which the last DATA frame and END_STREAM arrive right after the first emptiness check. */
    private static final class LateLastFrameQueue extends LinkedBlockingQueue<ByteBuffer> {
        private static final long serialVersionUID = 1L;
        private transient Http2Stream stream;
        private final AtomicBoolean arrived = new AtomicBoolean();

        @Override
        public boolean isEmpty() {
            boolean empty = super.isEmpty();
            arrive();
            return empty;
        }

        @Override
        public ByteBuffer take() throws InterruptedException {
            arrive();
            return super.take();
        }

        /** What the connection thread does for a DATA frame that carries END_STREAM. */
        private void arrive() {
            if (arrived.compareAndSet(false, true)) {
                stream.offerData(ByteBuffer.wrap(new byte[] {1, 2, 3}));
                stream.signalEndStream();
            }
        }
    }

    @Test
    void theLastDataArrivingAfterTheReaderFoundNothingIsRead() throws Exception {
        var queue = new LateLastFrameQueue();
        var stream = new Http2Stream(1, 65_535, 65_535, null, _ -> {}, queue);
        queue.stream = stream;

        assertArrayEquals(new byte[] {1, 2, 3}, readAll(stream));
    }

    /**
     * A gRPC deadline cancels a stream its connection still feeds: the cancel queues a wake-up buffer, and drops the body
     * queued and what arrives later (BUG-20270101-114). The body is cut: its read fails, and the wake-up buffer, or the
     * END_STREAM that comes after, never ends it as a whole body.
     */
    @Test
    void aCancelCutsABodyWithDataQueuedInsteadOfEndingItCleanly() {
        var stream = new Http2Stream(1, 65_535, 65_535);
        stream.offerData(ByteBuffer.wrap(new byte[] {4}));
        stream.cancel();
        stream.offerData(ByteBuffer.wrap(new byte[] {5}));
        stream.signalEndStream();

        assertThrows(IOException.class, () -> readAll(stream));
    }

    private static byte[] readAll(Http2Stream stream) throws IOException {
        try (InputStream body = stream.createBody().asInputStream()) {
            return body.readAllBytes();
        }
    }
}
