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
package io.vidocq.transport.chappe.grpc.internal;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The bytes the gRPC calls of one HTTP/2 connection may hold inflated at once (BUG-20261204-04).
 * <p>
 * A gzip message of 4 KiB inflates to the 4 MiB message limit: without a bound per connection, the 100 streams of
 * one connection held about 400 MiB for 400 KiB on the wire. Each call is charged the inflated size of the last
 * message it received, until its handler asks for the next message, completes the call or returns. A message that
 * does not fit in what the connection has left is refused, and its call ends with {@code RESOURCE_EXHAUSTED}, unless
 * it inflates to {@value #SMALL_MESSAGE} bytes or less: such a message always passes, and is charged too. What the
 * calls of a connection are charged thus never exceeds the budget plus {@value #SMALL_MESSAGE} bytes per call.
 * <p>
 * Nothing waits for room: the streams of a connection never wait on each other, and flow control is untouched, as
 * the compressed bytes are read off the stream before they are inflated. The messages of one connection are
 * inflated one at a time, each stopping at the room left (or at {@value #SMALL_MESSAGE} bytes), so the inflation
 * itself does not allocate past that bound either, whatever the number of streams.
 * <p>
 * What it does not bound: a message the application keeps after it read the next one, completed the call or
 * returned; and the messages sent uncompressed, whose size is what the peer sends, not a multiple of it. The
 * number of connections is bounded through the {@linkplain GrpcServerInflateBudget budget of the whole server},
 * which the calls of every connection also draw on.
 * <p>
 * The budget is 32 MiB, or the number of bytes in the system property {@value #LIMIT_PROPERTY}, read when a
 * connection starts; a value that is not a number of bytes, zero or more, keeps the default with a warning.
 */
public final class GrpcInflateBudget {

    /** The system property that sets the budget of each new connection, in bytes. */
    static final String LIMIT_PROPERTY = "io.vidocq.chappe.grpc.inflateBudget";

    /** The default budget, 32 MiB: eight messages of the maximum size. */
    static final long DEFAULT_LIMIT = 8L * GrpcFrameReader.DEFAULT_MAX_MESSAGE_SIZE;

    /** The inflated size up to which a message always passes, whatever the room left: 64 KiB. */
    static final int SMALL_MESSAGE = 64 * 1024;

    private static final System.Logger LOG = System.getLogger(GrpcInflateBudget.class.getName());

    /**
     * The last value of the property and the budget it gave, so that a bad value is reported once rather than at
     * each connection. Keyed by the value: a stale entry, say one an ahead-of-time image kept, is never used for
     * another value.
     */
    private static final AtomicReference<Setting> LAST_SETTING = new AtomicReference<>();

    private final long limit;
    private final GrpcServerInflateBudget server;
    private final AtomicLong held = new AtomicLong();
    /** One inflation at a time: it sizes itself on the room left, which only a release can grow meanwhile. */
    private final ReentrantLock inflating = new ReentrantLock();

    /** The budget of a new connection: {@value #LIMIT_PROPERTY} as it is now, or 32 MiB. */
    public GrpcInflateBudget() {
        this(limitFrom(System.getProperty(LIMIT_PROPERTY)), GrpcServerInflateBudget.shared());
    }

    /**
     * @param limit the inflated bytes the calls of the connection may hold at once
     * @throws IllegalArgumentException if {@code limit} is negative
     */
    GrpcInflateBudget(long limit) {
        this(limit, new GrpcServerInflateBudget(Long.MAX_VALUE / 2));
    }

    /**
     * @param limit  the inflated bytes the calls of the connection may hold at once
     * @param server the budget of the whole server, which the calls of the connection draw on too
     * @throws IllegalArgumentException if {@code limit} is negative
     */
    GrpcInflateBudget(long limit, GrpcServerInflateBudget server) {
        if (limit < 0) throw new IllegalArgumentException("limit must be >= 0, got " + limit);
        this.limit = limit;
        this.server = server;
    }

    /** The budget a value of {@value #LIMIT_PROPERTY} sets: the default when it is absent or not a byte count. */
    static long limitFrom(String raw) {
        if (raw == null) return DEFAULT_LIMIT;
        Setting last = LAST_SETTING.get();
        if (last != null && last.raw().equals(raw)) return last.limit();
        long limit = parse(raw);
        LAST_SETTING.set(new Setting(raw, limit));
        return limit;
    }

    private static long parse(String raw) {
        try {
            long limit = Long.parseLong(raw.strip());
            if (limit >= 0) return limit;
        } catch (NumberFormatException _) {
            // reported below, as a negative value is
        }
        LOG.log(
                System.Logger.Level.WARNING,
                "{0}={1} is not a number of bytes (0 or more): the gRPC inflate budget of a connection stays {2} bytes",
                LIMIT_PROPERTY,
                raw,
                DEFAULT_LIMIT);
        return DEFAULT_LIMIT;
    }

    /** The inflated bytes the calls of the connection may hold at once. */
    long limit() {
        return limit;
    }

    /** The inflated bytes the calls of the connection are charged now. */
    long held() {
        return held.get();
    }

    /**
     * Inflates a gzip message, no further than one byte past {@code maxMessageSize}, nor past the room left unless
     * the message is small, and charges its size to the budget: the caller {@linkplain #release releases} it.
     *
     * @throws GrpcMessageTooLargeException if the message passes {@code maxMessageSize} or the room left
     * @throws GrpcFrameException           if it holds too long a run of empty gzip members
     * @throws IOException                  if it is not valid gzip
     */
    byte[] inflate(byte[] compressed, int maxMessageSize) throws IOException {
        inflating.lock();
        long reserved = 0;
        try (var gz = new GzipMessageInputStream(new ByteArrayInputStream(compressed))) {
            long room = Math.max(0L, limit - held.get());
            int floor = Math.min(SMALL_MESSAGE, maxMessageSize);
            // The room left, and a small message at least, never more than the message size limit.
            int connectionCap = Math.clamp(room, floor, maxMessageSize);
            // What the server has left may be less: the room is reserved, so that no other connection takes it.
            reserved = server.reserve(connectionCap, floor);
            int cap = (int) reserved;
            byte[] message = gz.readNBytes(cap);
            if (gz.read() != -1) {
                if (cap < connectionCap) {
                    throw new GrpcMessageTooLargeException("gRPC message inflates past the " + cap
                            + " bytes left of the server's inflate budget of " + server.limit() + " bytes");
                }
                throw cap == maxMessageSize
                        ? new GrpcMessageTooLargeException(maxMessageSize)
                        : new GrpcMessageTooLargeException("gRPC message inflates past the " + room
                                + " bytes left of its connection's budget of " + limit + " bytes");
            }
            server.give(reserved - message.length); // the message keeps its size, charged to the call
            reserved = 0;
            held.addAndGet(message.length);
            return message;
        } finally {
            server.give(reserved);
            inflating.unlock();
        }
    }

    /** Gives back {@code bytes} an {@link #inflate} charged. */
    void release(long bytes) {
        if (bytes > 0) {
            held.addAndGet(-bytes);
            server.give(bytes);
        }
    }

    private record Setting(String raw, long limit) {}
}
