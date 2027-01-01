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
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.time.Duration;

/**
 * The channels that bound the reads of a request, or of a WebSocket message, by {@code readTimeout}. By default each
 * blocking read is bounded by it (CHAPPE-022); an HTTP/1.1 request body uses a {@linkplain #makingProgress progress}
 * channel instead, described below. At the deadline the connection is closed, which wakes the read; the
 * read then throws {@link SocketTimeoutException}. It bounds each read, not the whole body: an upload
 * is not cut as long as each read makes progress within the timeout. Over plaintext a read returns
 * as soon as one byte arrives; over TLS it returns only once a whole TLS record (up to 16 KiB) is
 * received and decrypted, so a client must deliver each record within the timeout.
 *
 * <p>Cost on the hot path: bytes chappe already holds (the parse buffer, read by the body stream
 * before it reaches this channel, or bytes the {@link SslHandler} already decrypted) take no timer at
 * all. Any other read arms the read side of the connection's {@link ConnectionWatchdog}: a field
 * write and a compare-and-set, no thread started per read. The socket's blocking mode is never
 * switched: that would take the channel's write lock, and a body read would wait behind a blocked
 * response write.
 *
 * <p>A {@linkplain #total total} channel bounds its reads together instead: from {@link #restart()}, all
 * of them must end within the timeout, and each read is armed with the time left. It bounds an HTTP/1.1
 * request head (BUG-20261203-24): bounded per read, a client sending one byte just under the timeout,
 * again and again, would hold the connection for ever. It bounds, for the same reason, each framing
 * element of a chunked body (a chunk-size line, the line end after a chunk's data, the trailer section),
 * which brings the handler no data (BUG-20261204-05). Once the time is spent, a read throws without
 * closing the connection; a read still blocked at the deadline is woken by the watchdog's close.
 *
 * <p>A {@linkplain #makingProgress progress} channel bounds the reads of a request body together, as far as they
 * make no progress: the wait of its reads adds up until {@code minProgressBytes} bytes arrived, then starts afresh.
 * A body sent a byte at a time, each byte just within the timeout, is cut, a slow upload that keeps sending is not
 * (BUG-20270101-101).
 *
 * <p>A {@linkplain #startingWithin starting-within} channel stops starting reads once the timeout from
 * {@link #restart()} has passed, and bounds each read by the timeout on its own: all of them end within
 * twice the timeout. It bounds the drain of a body the handler left unread (BUG-20261204-05): a client that
 * keeps sending has its last read return, the drain ends between two reads, and the connection closes
 * gracefully; a total bound would have the watchdog close it in the middle of a read, with the client's
 * bytes still arriving.
 */
final class TimedReadChannel implements ReadableByteChannel {

    /** See {@link ConnectionWatchdog#MAX_TIMEOUT}. */
    static final Duration MAX_TIMEOUT = ConnectionWatchdog.MAX_TIMEOUT;

    /** How the timeout bounds the reads. */
    private enum Mode {
        /** Each read on its own. */
        EACH_READ,
        /** All the reads since {@link #restart()} together. */
        TOTAL,
        /** Each read on its own, and no read starts once the timeout since {@link #restart()} has passed. */
        STARTING_WITHIN,
        /** The waits of the reads together, until {@link #minProgressBytes} bytes arrived; then from zero again. */
        MAKING_PROGRESS
    }

    private final ReadableByteChannel delegate;
    private final ConnectionWatchdog watchdog;
    private final long timeoutNanos;
    private final long timeoutMillis;
    /** What is read, named by the timeout. */
    private final String subject;

    private final Mode mode;
    /** The bytes that start a new wait budget, in {@link Mode#MAKING_PROGRESS}. */
    private final int minProgressBytes;

    /** In {@link Mode#MAKING_PROGRESS}: what the reads waited, and the bytes they brought, since the last progress. */
    private long stalledNanos;

    private long bytesSinceProgress;
    /** The deadline set by {@link #restart()} ({@link System#nanoTime()}), unused in {@link Mode#EACH_READ}. */
    private long deadlineNanos;

    private TimedReadChannel(
            ReadableByteChannel delegate,
            ConnectionWatchdog watchdog,
            Duration timeout,
            String subject,
            Mode mode,
            int minProgressBytes) {
        this.minProgressBytes = minProgressBytes;
        this.delegate = delegate;
        this.watchdog = watchdog;
        this.timeoutNanos = ConnectionWatchdog.nanos(timeout);
        this.timeoutMillis = timeoutNanos / 1_000_000;
        this.subject = subject;
        this.mode = mode;
    }

    /**
     * {@code delegate} bounded by {@code timeout}, or {@code delegate} itself when {@code timeout}
     * is {@code null}, zero or negative (no bound). A timeout above {@link #MAX_TIMEOUT} is saturated.
     *
     * @param watchdog the connection's watchdog, which closes the connection at a deadline
     */
    static ReadableByteChannel of(ReadableByteChannel delegate, ConnectionWatchdog watchdog, Duration timeout) {
        return of(delegate, watchdog, timeout, "Request body");
    }

    /**
     * {@link #of(ReadableByteChannel, ConnectionWatchdog, Duration)}, whose timeout names {@code subject}: what
     * is being read ({@code "Request body"}, {@code "WebSocket message"}).
     */
    static ReadableByteChannel of(
            ReadableByteChannel delegate, ConnectionWatchdog watchdog, Duration timeout, String subject) {
        if (disabled(timeout)) return delegate;
        return new TimedReadChannel(delegate, watchdog, timeout, subject, Mode.EACH_READ, 0);
    }

    /**
     * {@code delegate} whose reads from each {@link #restart()} on must all end within {@code timeout}, or
     * {@code null} when {@code timeout} is {@code null}, zero or negative (no bound). Each read is armed
     * with the time left; once it is spent, a read throws {@link SocketTimeoutException} at once.
     *
     * @param subject what is read, named by the timeout ({@code "Request head"})
     */
    static TimedReadChannel total(
            ReadableByteChannel delegate, ConnectionWatchdog watchdog, Duration timeout, String subject) {
        if (disabled(timeout)) return null;
        return new TimedReadChannel(delegate, watchdog, timeout, subject, Mode.TOTAL, 0);
    }

    /**
     * {@code delegate} whose reads must start within {@code timeout} from each {@link #restart()}, each read bounded
     * by {@code timeout} on its own, or {@code null} when {@code timeout} is {@code null}, zero or negative (no
     * bound). Once the time is spent, a read throws {@link SocketTimeoutException} at once, without closing the
     * connection; a read started before may wait up to {@code timeout} for its bytes, so all of them end within
     * twice the timeout.
     *
     * @param subject what is read, named by the timeout ({@code "Request body drain"})
     */
    static TimedReadChannel startingWithin(
            ReadableByteChannel delegate, ConnectionWatchdog watchdog, Duration timeout, String subject) {
        if (disabled(timeout)) return null;
        return new TimedReadChannel(delegate, watchdog, timeout, subject, Mode.STARTING_WITHIN, 0);
    }

    /**
     * {@code delegate} whose reads wait {@code timeout} in all while they bring fewer than {@code minProgressBytes}
     * bytes, or {@code null} when {@code timeout} is {@code null}, zero or negative (no bound). Each read is armed
     * with what is left of the wait; once it is spent, a read throws {@link SocketTimeoutException} and the
     * connection is closed, as for a read past its timeout. {@link #restart()} starts the body's budget.
     *
     * @param subject what is read, named by the timeout ({@code "Request body"})
     */
    static TimedReadChannel makingProgress(
            ReadableByteChannel delegate,
            ConnectionWatchdog watchdog,
            Duration timeout,
            String subject,
            int minProgressBytes) {
        if (disabled(timeout)) return null;
        return new TimedReadChannel(delegate, watchdog, timeout, subject, Mode.MAKING_PROGRESS, minProgressBytes);
    }

    private static boolean disabled(Duration timeout) {
        return timeout == null || timeout.isZero() || timeout.isNegative();
    }

    /** Starts the deadline of a {@link #total total} or {@link #startingWithin starting-within} channel now; returns this channel. */
    TimedReadChannel restart() {
        deadlineNanos = System.nanoTime() + timeoutNanos;
        stalledNanos = 0;
        bytesSinceProgress = 0;
        return this;
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        if (watchdog.readFired()) throw timedOut(null);
        if (!dst.hasRemaining()) return delegate.read(dst);

        int ready = readIfReady(dst);
        if (ready != 0) return progressed(ready);

        long bound = bound();
        if (bound <= 0) throw timedOut(null); // a total or starting-within channel whose time is spent
        ConnectionWatchdog.Deadline deadline = watchdog.armRead(bound);
        if (deadline == null) throw timedOut(null);
        int n;
        boolean returned = false;
        long started = System.nanoTime();
        try {
            n = delegate.read(dst);
            returned = true;
        } catch (IOException e) {
            if (!watchdog.disarmRead(deadline)) throw timedOut(e);
            throw e;
        } finally {
            // Any other failure (an unchecked exception, an error) disarms the deadline too.
            if (!returned) watchdog.disarmRead(deadline);
        }
        if (!watchdog.disarmRead(deadline)) throw timedOut(null);
        if (mode == Mode.MAKING_PROGRESS) stalledNanos += System.nanoTime() - started;
        return progressed(n);
    }

    /** Counts {@code n} bytes read towards the progress that starts a new wait budget; returns {@code n}. */
    private int progressed(int n) {
        if (mode == Mode.MAKING_PROGRESS && n > 0) {
            bytesSinceProgress += n;
            if (bytesSinceProgress >= minProgressBytes) {
                bytesSinceProgress = 0;
                stalledNanos = 0;
            }
        }
        return n;
    }

    /** How long the next blocking read may wait; zero or negative once the time since {@link #restart()} is spent. */
    private long bound() {
        return switch (mode) {
            case EACH_READ -> timeoutNanos;
            case TOTAL -> deadlineNanos - System.nanoTime();
            case STARTING_WITHIN -> deadlineNanos - System.nanoTime() > 0 ? timeoutNanos : 0;
            case MAKING_PROGRESS -> timeoutNanos - stalledNanos;
        };
    }

    /**
     * Fast path: reads bytes chappe already holds, {@code 0} when there are none. Only the TLS
     * channel's decrypted bytes qualify: probing the socket would mean switching its blocking mode.
     */
    private int readIfReady(ByteBuffer dst) throws IOException {
        if (delegate instanceof SslHandler ssl && ssl.hasDecryptedInput()) return ssl.read(dst);
        return 0;
    }

    private SocketTimeoutException timedOut(IOException cause) {
        var timedOut = new SocketTimeoutException(subject + " read timed out after " + timeoutMillis + " ms");
        if (cause != null) timedOut.initCause(cause);
        return timedOut;
    }

    @Override
    public boolean isOpen() {
        return delegate.isOpen();
    }

    @Override
    public void close() throws IOException {
        delegate.close();
    }
}
