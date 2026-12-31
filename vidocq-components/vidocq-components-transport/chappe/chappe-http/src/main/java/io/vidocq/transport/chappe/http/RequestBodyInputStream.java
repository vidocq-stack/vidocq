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

import java.io.IOException;
import java.io.InputStream;
import java.io.Serial;
import java.nio.channels.ReadableByteChannel;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import io.vidocq.transport.chappe.api.RequestBodyTooLargeException;

/**
 * A request body stream reading the connection's own buffer and channel. Once a read failed (a
 * truncated body, a reset, an interrupt that closed the channel) the position in the byte stream
 * is unknown: {@link #failed()} tells the connection to close instead of draining the body and
 * parsing a next request (CHAPPE-013).
 */
abstract class RequestBodyInputStream extends InputStream {

    private volatile boolean failed;
    private volatile boolean tooLarge;
    /** The first {@link IOException} a read threw; set once, read from the connection's thread. */
    private final AtomicReference<IOException> readFailure = new AtomicReference<>();

    /**
     * Held by every read and by {@link #detach}: a read runs whole before the connection takes its
     * buffer back, whatever thread reads (BUG-20261205-105). A {@code ReentrantLock}, never a monitor:
     * a read may block on the channel, and a virtual thread must not pin its carrier.
     */
    private final ReentrantLock lock = new ReentrantLock();

    /** Guarded by {@link #lock}: the connection took its buffer and channel back. */
    private boolean detached;

    /** Whether a read of this body threw. */
    final boolean failed() {
        return failed;
    }

    /** Whether a read of this body threw a {@link RequestBodyTooLargeException} (CHAPPE-020). */
    final boolean failedTooLarge() {
        return tooLarge;
    }

    @Override
    public final int read() throws IOException {
        lock.lock();
        try {
            checkAttached();
            return readByte();
        } catch (IOException | RuntimeException e) {
            recordFailure(e);
            throw e;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public final int read(byte[] b, int off, int len) throws IOException {
        lock.lock();
        try {
            checkAttached();
            return readBytes(b, off, len);
        } catch (IOException | RuntimeException e) {
            recordFailure(e);
            throw e;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public final int available() {
        lock.lock();
        try {
            return detached ? 0 : availableBytes();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Ends this stream's use of the connection's buffer and channel, before the connection reads another
     * request through them or gives the buffer back to the server's pool (BUG-20261205-105): every later
     * read fails with an {@link IOException}. A read in progress on another thread finishes first; a read
     * that blocks on the channel holds the buffer until the channel is closed.
     *
     * @return {@code false} when a read in progress still held the buffer after {@code timeoutNanos}:
     *         the buffer must not be used again
     */
    final boolean detach(long timeoutNanos) {
        if (!lock.tryLock()) { // free at once even on an interrupted thread (the server stops)
            try {
                if (!lock.tryLock(timeoutNanos, TimeUnit.NANOSECONDS)) return false;
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        try {
            detached = true;
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void checkAttached() throws IOException {
        if (detached) throw new IOException("The connection of this request body ended");
    }

    /**
     * The first {@link IOException} a read of this body threw ({@code null} when none did): the very exception, so
     * that the connection can tell it, escaping the handler, from another failure of the application
     * (BUG-20261209-120).
     */
    final IOException readFailure() {
        return readFailure.get();
    }

    private void recordFailure(Exception e) {
        if (e instanceof RequestBodyTooLargeException) tooLarge = true;
        if (e instanceof IOException io) readFailure.compareAndSet(null, io);
        failed = true;
    }

    /** {@link InputStream#read()}. */
    abstract int readByte() throws IOException;

    /** {@link InputStream#read(byte[], int, int)}. */
    abstract int readBytes(byte[] b, int off, int len) throws IOException;

    /** {@link InputStream#available()}. */
    abstract int availableBytes();

    /**
     * Bounds what is left of this body to {@code maxBytes} more bytes on the wire, for the drain of a
     * body the handler left unread (CHAPPE-021). A stream whose wire bytes are its data bytes needs
     * nothing: the drain counts what it reads. A stream that also reads framing overrides this, and a
     * read that would take it past the bound fails with a {@link DrainBudgetExceededException}.
     */
    void limitRemainingWireBytes(long maxBytes) {}

    /**
     * Reads what is left of this body from {@code channel} instead of the channel it was given: the drain of a body
     * the handler left unread reads it through a channel whose reads are bounded as a whole, not one by one
     * (BUG-20261204-05). Bytes already in the connection's buffer are read first, as before.
     */
    abstract void readRestFrom(ReadableByteChannel channel);

    /**
     * The body breaks the rules of its framing, or one of its bounds that is not {@code maxRequestSize}: a chunked
     * body not framed as RFC 9112 §7.1 writes it, or a trailer section past the limits of a request head
     * (BUG-20261205-85, BUG-20261205-84). An error of the client: escaping the handler, as is or as the cause of
     * another exception, it is answered {@code 400}.
     */
    static final class MalformedBodyException extends IOException {

        @Serial
        private static final long serialVersionUID = 1L;

        MalformedBodyException(String message) {
            super(message);
        }
    }

    /** What is left of the body exceeds the drain budget: the connection closes instead (CHAPPE-021). */
    static final class DrainBudgetExceededException extends IOException {

        @Serial
        private static final long serialVersionUID = 1L;

        DrainBudgetExceededException(long maxBytes) {
            super("More than " + maxBytes + " bytes of the request body left to drain");
        }
    }
}
