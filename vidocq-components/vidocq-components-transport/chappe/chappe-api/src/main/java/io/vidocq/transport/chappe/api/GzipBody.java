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
package io.vidocq.transport.chappe.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * A body gzipped as it is read, for {@link Filter#gzip(int)}: the server's read of it reads the source, a buffer at a
 * time, and compresses what it got, so the memory a response holds is the deflater's, whatever the length of the
 * source, and an endless source streams (BUG-20261210-4). Nothing is read before the server sends the body. When the
 * source has nothing more to give at once ({@link InputStream#available()} is 0), what was compressed so far is
 * flushed: the client gets the bytes of a live source as they come, not when the deflater's block is full.
 * <p>
 * Its length is unknown: the response is sent chunked over HTTP/1.1.
 * <p>
 * The deflater of a response holds native memory (about 256 KiB) from the moment its stream is opened until that stream
 * is closed, and a peer that leaves its windows nearly closed keeps responses in flight: at most {@value #MAX_DEFLATERS}
 * streams are open at once, in the process; another waits, holding nothing, for one to close (BUG-20270101-107).
 */
final class GzipBody implements Body {

    /** The gzip streams that may be open at once in the process, each with a deflater of native memory. */
    static final int MAX_DEFLATERS = 512;

    private static final Semaphore DEFLATERS = new Semaphore(MAX_DEFLATERS);

    private final Body source;
    private final Semaphore permits;
    private final AtomicBoolean released = new AtomicBoolean();

    /** The stream last handed out, closed by {@link #release()}: its deflater's memory is native. */
    private final AtomicReference<InputStream> opened = new AtomicReference<>();

    GzipBody(Body source) {
        this(source, DEFLATERS);
    }

    /** A body whose streams draw on {@code permits}: a test gives it permits of its own. */
    GzipBody(Body source, Semaphore permits) {
        this.source = Objects.requireNonNull(source, "source");
        this.permits = permits;
    }

    /** The streams that may still be opened before one has to wait, for the process. */
    static int availableDeflaters() {
        return DEFLATERS.availablePermits();
    }

    @Override
    public long contentLength() {
        return -1;
    }

    @Override
    public InputStream asInputStream() {
        try {
            permits.acquire();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new InterruptedIOException("Interrupted while waiting for a gzip stream"));
        }
        InputStream opening;
        try {
            opening = source.asInputStream();
        } catch (RuntimeException e) {
            permits.release(); // the source could not be opened: no stream will give the permit back
            throw e;
        }
        var in = new GzipInputStream(opening, permits::release);
        opened.set(in);
        return in;
    }

    @Override
    public Flow.Publisher<ByteBuffer> asPublisher() {
        return Body.of(asInputStream()).asPublisher();
    }

    /** Ends the deflater of the stream handed out, and releases the source, once. */
    @Override
    public void release() {
        if (!released.compareAndSet(false, true)) return;
        InputStream in = opened.get();
        if (in != null) {
            try {
                in.close();
            } catch (IOException | RuntimeException _) {
                // best-effort: releasing never fails the exchange
            }
        }
        source.release();
    }

    /**
     * The gzip member (RFC 1952) of a source stream: a header, the deflated bytes, then the CRC-32 and the length.
     * One thread reads it; {@link #close()} may come from another one, the server's release while a read waits for
     * the source: it closes the source, which ends that read, and ends the deflater once no read uses it.
     */
    static final class GzipInputStream extends InputStream {

        /** Magic, deflate, no flag, no time, no extra flag, unknown OS: what {@code GZIPOutputStream} writes. */
        private static final byte[] HEADER = {0x1f, (byte) 0x8b, Deflater.DEFLATED, 0, 0, 0, 0, 0, 0, (byte) 0xff};

        private static final int TRAILER_LENGTH = 8;

        private final InputStream source;
        /** Given back once, when the stream is closed and its deflater ended. */
        private final Runnable onClose;

        private final Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        private final CRC32 crc = new CRC32();
        private final byte[] input = new byte[8192];
        private final byte[] output = new byte[8192];
        private final byte[] one = new byte[1];

        /** Held around each use of {@link #deflater}, never around a read of the source. */
        private final ReentrantLock deflaterLock = new ReentrantLock();

        /** The bytes handed out next, from {@code position} to {@code limit}: the header, deflated bytes, the trailer. */
        private byte[] pending = HEADER;

        private int position;
        private int limit = HEADER.length;
        private boolean trailerPending = true;
        private int flush = Deflater.NO_FLUSH;
        private volatile boolean closed;

        GzipInputStream(InputStream source) {
            this(source, () -> {});
        }

        GzipInputStream(InputStream source, Runnable onClose) {
            this.source = source;
            this.onClose = onClose;
        }

        @Override
        public int read() throws IOException {
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            ensureOpen();
            if (len == 0) return 0;
            if (position == limit && !fill()) return -1;
            int n = Math.min(len, limit - position);
            System.arraycopy(pending, position, b, off, n);
            position += n;
            return n;
        }

        /** Makes the next deflated bytes, or the trailer, pending; {@code false} once the trailer was handed out. */
        private boolean fill() throws IOException {
            if (!trailerPending) return false;
            int n = deflate();
            if (n > 0) {
                pending = output;
                limit = n;
            } else {
                pending = trailer();
                limit = TRAILER_LENGTH;
                trailerPending = false;
            }
            position = 0;
            return true;
        }

        /** Deflates into {@link #output}, reading the source when the deflater needs it; {@code -1} once it finished. */
        private int deflate() throws IOException {
            int n = deflateLocked();
            while (n == 0) {
                feed();
                n = deflateLocked();
            }
            return n;
        }

        /**
         * What the deflater gives now: {@code 0} when it needs input, {@code -1} once it finished. A flush is over once
         * a call leaves room in {@link #output}: asked again, the deflater would write another empty block.
         */
        private int deflateLocked() throws IOException {
            deflaterLock.lock();
            try {
                ensureOpen();
                if (deflater.finished()) return -1;
                int n = deflater.deflate(output, 0, output.length, flush);
                if (n < output.length) flush = Deflater.NO_FLUSH;
                return n;
            } finally {
                deflaterLock.unlock();
            }
        }

        /** Gives the deflater the source's next bytes, or tells it the source ended. */
        private void feed() throws IOException {
            int n = source.read(input);
            int nextFlush = n > 0 && source.available() > 0 ? Deflater.NO_FLUSH : Deflater.SYNC_FLUSH;
            deflaterLock.lock();
            try {
                ensureOpen();
                if (n < 0) {
                    deflater.finish();
                } else if (n > 0) {
                    crc.update(input, 0, n);
                    deflater.setInput(input, 0, n);
                    flush = nextFlush;
                }
            } finally {
                deflaterLock.unlock();
            }
        }

        /** The CRC-32 and the length modulo 2^32 of the source, little-endian. */
        private byte[] trailer() throws IOException {
            long length;
            deflaterLock.lock();
            try {
                ensureOpen();
                length = deflater.getBytesRead();
            } finally {
                deflaterLock.unlock();
            }
            long crcValue = crc.getValue();
            var bytes = new byte[TRAILER_LENGTH];
            for (int i = 0; i < 4; i++) {
                bytes[i] = (byte) (crcValue >>> (8 * i));
                bytes[4 + i] = (byte) (length >>> (8 * i));
            }
            return bytes;
        }

        private void ensureOpen() throws IOException {
            if (closed) throw new IOException("Stream closed");
        }

        /** Closes the source, which ends a read waiting for it, then ends the deflater. Idempotent. */
        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                source.close();
            } finally {
                deflaterLock.lock();
                try {
                    deflater.end();
                } finally {
                    deflaterLock.unlock();
                    onClose.run();
                }
            }
        }
    }
}
