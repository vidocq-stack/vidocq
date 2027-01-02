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
package io.vidocq.jakartaee.cassini.internal;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.HashMap;
import java.util.Map;

/**
 * The bytes of the request entities Cassini holds on the heap at once, for the requests of all the clients of the
 * server, and the share of them one client address may hold.
 *
 * <p>Cassini reads the entity of a request whole before a reader gets it, at most
 * {@value RequestBodies#DEFAULT_MAX_ENTITY_SIZE} bytes of it for each request ({@code maxEntitySize}). Nothing counted
 * them across requests: many requests in flight, each below its own bound, held as much as their number times the
 * bound. A transport reading the bytes does not help: it gives them back to its windows once Cassini read them
 * (Chappe's HTTP/2 windows, 100 streams of 10 MiB on one connection: about 1 GiB).</p>
 *
 * <p>A read reserves the room for what it keeps, {@linkplain #reserve(Object, long) before it keeps it}, and the end of
 * the request gives it back. What does not fit in what the server has left is refused with {@code 503}; what does not
 * fit in the share of its client address, a quarter of the budget, with {@code 413}, so that a client address leaves
 * room for the others. Nothing waits for room. The shape is the one of Chappe's budget for the gRPC messages it
 * inflates.</p>
 *
 * <p>The budget is 256 MiB, twenty-five bodies of the default bound. The system property {@value #LIMIT_PROPERTY} sets it,
 * a number of bytes read once, when the first request needs it; {@code 0} switches the budget off; a value that is no
 * number of bytes, zero or more, keeps the default with a warning.</p>
 */
final class RequestEntityBudget {

    /** The system property that sets the budget of the server, in bytes; {@code 0} for none. */
    static final String LIMIT_PROPERTY = "io.vidocq.cassini.requestEntityBudget";

    /** The default budget: 256 MiB. */
    static final long DEFAULT_LIMIT = 256L * 1024 * 1024;

    /** The share of the budget one client address may hold: a quarter of it. */
    static final int PEER_SHARE_DIVISOR = 4;

    private static final System.Logger LOG = System.getLogger(RequestEntityBudget.class.getName());

    private static final java.util.concurrent.atomic.AtomicReference<RequestEntityBudget> SHARED =
            new java.util.concurrent.atomic.AtomicReference<>();

    private final long limit;
    private final long peerLimit;
    /** What the requests of the server hold, and what each client address holds: changed together, under the lock. */
    private final Object lock = new Object();
    private final Map<Object, Long> heldByPeer = new HashMap<>();
    private long held;

    /**
     * @param limit the bytes the requests of the server may hold at once; {@code 0} for no budget
     * @throws IllegalArgumentException if {@code limit} is negative
     */
    RequestEntityBudget(long limit) {
        if (limit < 0) throw new IllegalArgumentException("limit must be >= 0, got " + limit);
        this.limit = limit;
        this.peerLimit = limit / PEER_SHARE_DIVISOR;
    }

    /** The budget of the process, made from {@value #LIMIT_PROPERTY} when first needed. */
    static RequestEntityBudget shared() {
        RequestEntityBudget budget = SHARED.get();
        if (budget != null) return budget;
        SHARED.compareAndSet(null, new RequestEntityBudget(limitFrom(System.getProperty(LIMIT_PROPERTY))));
        return SHARED.get();
    }

    /** Replaces the budget of the process (a test seam); {@code null} has the next call read the property again. */
    static RequestEntityBudget replaceShared(RequestEntityBudget budget) {
        return SHARED.getAndSet(budget);
    }

    /** The budget a value of {@value #LIMIT_PROPERTY} sets: the default when it is absent or not a byte count. */
    static long limitFrom(String raw) {
        if (raw == null) return DEFAULT_LIMIT;
        try {
            long value = Long.parseLong(raw.strip());
            if (value >= 0) return value;
        } catch (NumberFormatException _) {
            // reported below, as a negative value is
        }
        LOG.log(System.Logger.Level.WARNING, "{0}={1} is not a number of bytes (0 or more): the request entity budget"
                + " stays {2} bytes", LIMIT_PROPERTY, raw, DEFAULT_LIMIT);
        return DEFAULT_LIMIT;
    }

    /** The key of the client address at {@code remote}: its IPv4 address, or its IPv6 /64 prefix; {@code null} if unknown. */
    static Object peerOf(SocketAddress remote) {
        if (!(remote instanceof InetSocketAddress inet)) return null;
        InetAddress address = inet.getAddress();
        if (address instanceof Inet4Address) return address;
        if (address instanceof Inet6Address) {
            byte[] bytes = address.getAddress();
            long high = 0;
            for (int i = 0; i < 8; i++) high = (high << 8) | (bytes[i] & 0xFF);
            return high;
        }
        return null;
    }

    /** Whether the budget counts anything. */
    boolean enabled() {
        return limit > 0;
    }

    /** The bytes the requests of the server may hold at once. */
    long limit() {
        return limit;
    }

    /** The bytes one client address may hold at once: a quarter of the budget. */
    long peerLimit() {
        return peerLimit;
    }

    /** The bytes the requests of the server are charged now. */
    long held() {
        synchronized (lock) {
            return held;
        }
    }

    /** The bytes the requests of {@code peer} are charged now. */
    long held(Object peer) {
        synchronized (lock) {
            return heldByPeer.getOrDefault(peer, 0L);
        }
    }

    /**
     * Reserves {@code wanted} bytes for a request of the client address {@code peer}, all of them or none.
     *
     * @param peer the key of the client address ({@link #peerOf}); {@code null} when it is unknown, which only the
     *             budget of the server bounds
     * @return {@link Grant#GRANTED}, or the limit that refused: the server's or the share of the address
     */
    Grant reserve(Object peer, long wanted) {
        synchronized (lock) {
            if (wanted > limit - held) return Grant.SERVER_FULL;
            if (peer != null && wanted > peerLimit - heldByPeer.getOrDefault(peer, 0L)) return Grant.PEER_FULL;
            held += wanted;
            if (peer != null) heldByPeer.merge(peer, wanted, Long::sum);
            return Grant.GRANTED;
        }
    }

    /** Gives back {@code bytes} a {@link #reserve} granted. */
    void give(Object peer, long bytes) {
        if (bytes <= 0) return;
        synchronized (lock) {
            held -= bytes;
            if (peer != null) heldByPeer.computeIfPresent(peer, (_, mine) -> mine > bytes ? mine - bytes : null);
        }
    }

    /** What a {@link #reserve} came to. */
    enum Grant {
        GRANTED,
        /** The server has no room left: {@code 503}. */
        SERVER_FULL,
        /** The client address holds its share: {@code 413}. */
        PEER_FULL
    }
}
