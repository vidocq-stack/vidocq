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

import java.util.HashMap;
import java.util.Map;

/**
 * The bytes of request bodies the HTTP/2 streams of all the connections of the process may hold queued and unread at
 * once, on top of the receive window of each connection, and the share of them one client address may hold.
 * <p>
 * A connection's window bounds what it buffers for bodies nobody reads, but a client that opens many connections
 * multiplies it: a thousand connections of one address each held a window of unread body, about a gigabyte of heap.
 * Every stream therefore also charges the bytes it queues here, and gives them back as its handler reads them or the
 * stream drops them. A DATA frame that does not fit in what the server has left, or in what is left of the share of
 * its client address, is refused: its stream is reset. Nothing waits for room.
 * <p>
 * One client address (an IPv4 address, an IPv6 /64 prefix: the key of the connection limits) may hold at most a
 * quarter of the budget, so that a client that opens the connections its address is allowed leaves room for the
 * others. The budget is 256 MiB: a server whose handlers read their bodies as they arrive holds a few windows of it
 * at most, while what a flood of connections pins stays bounded by it, not proportional to their number. It can be
 * set with the system property {@value #LIMIT_PROPERTY}, a number of bytes read once, when the first connection needs
 * it; a value that is not a number of bytes, zero or more, keeps the default with a warning.
 */
final class Http2RequestBodyBudget {

    /** The system property that sets the budget of the process, in bytes. */
    static final String LIMIT_PROPERTY = "io.vidocq.chappe.http2.requestBodyBudget";

    /** The default budget: 256 MiB. */
    static final long DEFAULT_LIMIT = 256L << 20;

    /** The share of the budget one client address may hold: a quarter of it. */
    static final int PEER_SHARE_DIVISOR = 4;

    private static final System.Logger LOG = System.getLogger(Http2RequestBodyBudget.class.getName());

    private final long limit;
    private final long peerLimit;
    /** What the streams hold, and what each client address holds: changed together, under the lock. */
    private final Object lock = new Object();

    private final Map<Object, Long> heldByPeer = new HashMap<>();
    private long held;

    /**
     * @param limit the bytes the streams of the process may hold queued and unread at once
     * @throws IllegalArgumentException if {@code limit} is negative
     */
    Http2RequestBodyBudget(long limit) {
        if (limit < 0) throw new IllegalArgumentException("limit must be >= 0, got " + limit);
        this.limit = limit;
        this.peerLimit = limit / PEER_SHARE_DIVISOR;
    }

    /** The budget of the process. */
    static Http2RequestBodyBudget shared() {
        return Holder.SHARED;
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
        LOG.log(
                System.Logger.Level.WARNING,
                "{0}={1} is not a number of bytes (0 or more): the HTTP/2 request body budget stays {2} bytes",
                LIMIT_PROPERTY,
                raw,
                DEFAULT_LIMIT);
        return DEFAULT_LIMIT;
    }

    /** The bytes the streams of the process may hold at once. */
    long limit() {
        return limit;
    }

    /** The bytes one client address may hold at once: a quarter of the budget. */
    long peerLimit() {
        return peerLimit;
    }

    /** The bytes the streams are charged now. */
    long held() {
        synchronized (lock) {
            return held;
        }
    }

    /** The bytes the streams of {@code peer} are charged now. */
    long held(Object peer) {
        synchronized (lock) {
            return heldByPeer.getOrDefault(peer, 0L);
        }
    }

    /**
     * Charges {@code bytes} to the client address {@code peer}, all of them or none.
     *
     * @param peer the key of the client address ({@code OrphanedHandlers.peerOf}); {@code null} when it is unknown,
     *     which only the budget of the process bounds
     * @return whether they fit in what the process has left and in what is left of the share of {@code peer}
     */
    boolean tryCharge(Object peer, long bytes) {
        if (bytes <= 0) return true;
        synchronized (lock) {
            if (bytes > limit - held) return false;
            if (peer != null && bytes > peerLimit - heldByPeer.getOrDefault(peer, 0L)) return false;
            held += bytes;
            if (peer != null) heldByPeer.merge(peer, bytes, Long::sum);
            return true;
        }
    }

    /** Gives back {@code bytes} a {@link #tryCharge} accepted: read, or dropped with the body. */
    void give(Object peer, long bytes) {
        if (bytes <= 0) return;
        synchronized (lock) {
            held = Math.max(0, held - bytes);
            if (peer != null) heldByPeer.computeIfPresent(peer, (_, mine) -> mine > bytes ? mine - bytes : null);
        }
    }

    private static final class Holder {
        static final Http2RequestBodyBudget SHARED =
                new Http2RequestBodyBudget(limitFrom(System.getProperty(LIMIT_PROPERTY)));

        private Holder() {}
    }
}
