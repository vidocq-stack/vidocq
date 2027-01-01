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

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Objects;

import io.vidocq.transport.chappe.api.RequestBodyTooLargeException;

/**
 * InputStream fed by the DATA frame queue of an HTTP/2 stream.
 * <p>
 * Blocks on {@link Http2Stream#pollData()} when no data is available (natural on virtual
 * threads), at most {@code readTimeout} in all while the body brings less than 1 KiB, or, for a gRPC call, until the
 * stream was idle for {@code streamIdleTimeout}: the queue is fed by the connection thread, so the
 * wait is a timed park, without a timer thread. Every byte consumed is reported to the stream, which
 * reopens the peer's stream window and the connection window as the body is read (CHAPPE-024).
 */
final class Http2BodyInputStream extends InputStream {

    private final Http2Stream stream;
    private ByteBuffer current;

    Http2BodyInputStream(Http2Stream stream) {
        this.stream = stream;
    }

    @Override
    public int read() throws IOException {
        if (!ensureBuffer()) return -1;
        int b = current.get() & 0xFF;
        stream.bodyRead(1);
        return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        Objects.checkFromIndexSize(off, len, b.length);
        if (len == 0) return 0; // InputStream contract: never block for zero bytes (InputStream.readNBytes asks)
        if (!ensureBuffer()) return -1;
        int toRead = Math.min(len, current.remaining());
        current.get(b, off, toRead);
        stream.bodyRead(toRead);
        return toRead;
    }

    @Override
    public int available() {
        return current != null ? current.remaining() : 0;
    }

    /**
     * Makes bytes available, or returns {@code false} at a clean end of the body (END_STREAM).
     * A stream reset by the peer, or cut by the end of its connection, before its END_STREAM
     * fails the read: a truncated body must never pass for a complete one. A wait for the next
     * DATA frame longer than {@code readTimeout} fails it too (CHAPPE-024), and so does a body past
     * {@code maxRequestSize}, with {@link RequestBodyTooLargeException} (CHAPPE-025). The stream keeps the
     * first failure, which the connection then tells from a failure of the application (BUG-20261210-47), and
     * every later read throws it again: a new exception there would pass for one of the application.
     */
    private boolean ensureBuffer() throws IOException {
        IOException failed = stream.bodyReadFailure();
        if (failed != null) throw failed;
        try {
            return awaitBuffer();
        } catch (IOException e) {
            stream.bodyReadFailed(e);
            throw e;
        }
    }

    private boolean awaitBuffer() throws IOException {
        while (current == null || !current.hasRemaining()) {
            failIfTooLarge();
            // The flags are read before the queue: the connection thread queues a DATA frame, then records
            // END_STREAM, so a queue found empty after the flag holds no DATA left to read. An empty buffer
            // only wakes the reader up and says nothing about what is queued behind it.
            boolean ended = stream.isEndStreamReceived();
            boolean cancelled = stream.isCancelled();
            if (stream.isDataQueueEmpty()) {
                if (stream.isBodyDropped()) throw streamReset(); // a cancelled stream dropped what it queued
                if (ended) return false;
                if (cancelled) throw streamReset();
            }
            current = pollData();
            failIfTooLarge(); // the frame that passed the limit is never handed out
            if (current == null) throw readTimedOut();
        }
        return true;
    }

    /**
     * The next DATA buffer, or {@code null} once the read timeout elapsed. An interrupt (the server stops) fails the
     * read with an {@link InterruptedIOException}, the interrupt kept: the connection tells it from a failure of the
     * client (BUG-20261210-147).
     */
    private ByteBuffer pollData() throws IOException {
        try {
            return stream.pollData();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            var interrupted = new InterruptedIOException("Interrupted while reading HTTP/2 body");
            interrupted.initCause(e);
            throw interrupted;
        }
    }

    /** Fails the read once the body went past its limit, unless the stream is exempt (CHAPPE-025). */
    private void failIfTooLarge() throws RequestBodyTooLargeException {
        if (stream.rejectBody()) {
            current = null;
            throw new RequestBodyTooLargeException(stream.bodyLimit());
        }
    }

    /**
     * The failure of a read that waited too long. A stream with a body read timeout waited it in all with fewer than
     * {@link Http2Stream#MIN_PROGRESS_BYTES} received (BUG-20261210-83). A stream without one, a gRPC call, saw no
     * DATA either way for its idle timeout: it is marked so, which tells the gRPC layer to end the call with {@code
     * UNAVAILABLE}, then reset the stream (BUG-20261210-84).
     */
    private SocketTimeoutException readTimedOut() {
        Duration timeout = stream.bodyReadTimeout();
        if (timeout != null) {
            var slow = new SocketTimeoutException("HTTP/2 request body read on stream " + stream.streamId()
                    + " received fewer than " + Http2Stream.MIN_PROGRESS_BYTES + " bytes in "
                    + timeout.toMillis() + " ms of waiting");
            // A gRPC message that stopped arriving ends its call as an idle one does: UNAVAILABLE (BUG-20270101-103).
            if (stream.isMessageReadBound()) stream.markIdleTimedOut(slow);
            return slow;
        }
        Duration idle = stream.streamIdleTimeout();
        var failure = new SocketTimeoutException("HTTP/2 stream " + stream.streamId() + " moved no DATA either way for "
                + (idle == null ? 0 : idle.toMillis()) + " ms");
        stream.markIdleTimedOut(failure);
        return failure;
    }

    private IOException streamReset() {
        return new IOException("HTTP/2 stream " + stream.streamId() + " reset before the end of its request body");
    }
}
