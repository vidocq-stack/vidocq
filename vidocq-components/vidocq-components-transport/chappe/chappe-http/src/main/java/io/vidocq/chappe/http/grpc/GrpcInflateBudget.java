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
package io.vidocq.chappe.http.grpc;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The bytes the gRPC calls of one HTTP/2 connection may hold inflated at once (BUG-20261204-04).
 * <p>
 * A gzip message of 4 KiB inflates to the 4 MiB message limit: without a bound per connection, the 100 streams of
 * one connection held about 400 MiB for 400 KiB on the wire. Each call is charged the inflated size of the last
 * message it received, until its handler asks for the next message or returns. A message that does not fit in what
 * the connection has left is refused, and its call ends with {@code RESOURCE_EXHAUSTED}.
 * <p>
 * Nothing waits for room: the streams of a connection never wait on each other, and flow control is untouched, as
 * the compressed bytes are read off the stream before they are inflated. The messages of one connection are
 * inflated one at a time, each stopping at the room left, so the inflation itself never allocates past the budget
 * either, whatever the number of streams. Messages sent uncompressed are not charged: their size is what the peer
 * sends, not a multiple of it.
 */
public final class GrpcInflateBudget {

    /** The default budget, 32 MiB: eight messages of the maximum size. */
    public static final long DEFAULT_LIMIT = 8L * GrpcFrameReader.DEFAULT_MAX_MESSAGE_SIZE;

    private final long limit;
    private final AtomicLong held = new AtomicLong();
    /** One inflation at a time: it sizes itself on the room left, which only a release can grow meanwhile. */
    private final ReentrantLock inflating = new ReentrantLock();

    /** A budget of {@link #DEFAULT_LIMIT}. */
    public GrpcInflateBudget() {
        this(DEFAULT_LIMIT);
    }

    /**
     * @param limit the inflated bytes the calls of the connection may hold at once
     * @throws IllegalArgumentException if {@code limit} is negative
     */
    public GrpcInflateBudget(long limit) {
        if (limit < 0) throw new IllegalArgumentException("limit must be >= 0, got " + limit);
        this.limit = limit;
    }

    /** The inflated bytes the calls of the connection may hold at once. */
    public long limit() {
        return limit;
    }

    /** The inflated bytes the calls of the connection hold now. */
    public long held() {
        return held.get();
    }

    /**
     * Inflates a gzip message, no further than one byte past {@code maxMessageSize} nor past the room left, and
     * charges its size to the budget: the caller {@linkplain #release releases} it.
     *
     * @throws GrpcMessageTooLargeException if the message passes {@code maxMessageSize} or the room left
     * @throws GrpcFrameException           if it holds too long a run of empty gzip members
     * @throws IOException                  if it is not valid gzip
     */
    byte[] inflate(byte[] compressed, int maxMessageSize) throws IOException {
        inflating.lock();
        try (var gz = new GzipMessageInputStream(new ByteArrayInputStream(compressed))) {
            long room = limit - held.get();
            int cap = (int) Math.min(maxMessageSize, room);
            byte[] message = gz.readNBytes(cap);
            if (gz.read() != -1) {
                throw cap == maxMessageSize
                        ? new GrpcMessageTooLargeException(maxMessageSize)
                        : new GrpcMessageTooLargeException(
                                "gRPC messages inflated on this connection exceed its budget of " + limit + " bytes");
            }
            held.addAndGet(message.length);
            return message;
        } finally {
            inflating.unlock();
        }
    }

    /** Gives back {@code bytes} an {@link #inflate} charged. */
    void release(long bytes) {
        if (bytes > 0) held.addAndGet(-bytes);
    }
}
