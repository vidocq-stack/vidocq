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

import java.util.concurrent.atomic.AtomicLong;

/**
 * The bytes the gRPC calls of all the connections of the server may hold inflated at once, on top of the budget of
 * each connection ({@link GrpcInflateBudget}).
 * <p>
 * A connection that stays within its own budget is not enough: a client that opens many connections multiplies it,
 * each connection inflating up to its share at the same time. Every {@link GrpcInflateBudget} of the process
 * therefore also draws on this one. A message that does not fit in what the server has left is refused as one that
 * does not fit in what its connection has left is, with {@code RESOURCE_EXHAUSTED}, unless it inflates to
 * {@value GrpcInflateBudget#SMALL_MESSAGE} bytes or less: such a message always passes, and is charged too. Nothing
 * waits for room.
 * <p>
 * The budget is 256 MiB, eight times the default budget of a connection: eight connections can fill their own
 * before the server's is reached, which a server used by a handful of busy gRPC clients never meets, while the heap
 * a flood of connections can pin through inflation stays bounded, not proportional to their number. It can be set
 * with the system property {@value #LIMIT_PROPERTY}, a number of bytes read once, when the first connection needs
 * it; a value that is not a number of bytes, zero or more, keeps the default with a warning.
 */
final class GrpcServerInflateBudget {

    /** The system property that sets the budget of the server, in bytes. */
    static final String LIMIT_PROPERTY = "io.vidocq.chappe.grpc.serverInflateBudget";

    /** The default budget, 256 MiB: eight default budgets of a connection. */
    static final long DEFAULT_LIMIT = 8L * GrpcInflateBudget.DEFAULT_LIMIT;

    private static final System.Logger LOG = System.getLogger(GrpcServerInflateBudget.class.getName());

    private final long limit;
    private final AtomicLong held = new AtomicLong();

    /**
     * @param limit the inflated bytes the calls of the server may hold at once
     * @throws IllegalArgumentException if {@code limit} is negative
     */
    GrpcServerInflateBudget(long limit) {
        if (limit < 0) throw new IllegalArgumentException("limit must be >= 0, got " + limit);
        this.limit = limit;
    }

    /** The budget of the process. */
    static GrpcServerInflateBudget shared() {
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
                "{0}={1} is not a number of bytes (0 or more): the gRPC inflate budget of the server stays {2} bytes",
                LIMIT_PROPERTY,
                raw,
                DEFAULT_LIMIT);
        return DEFAULT_LIMIT;
    }

    /** The inflated bytes the calls of the server may hold at once. */
    long limit() {
        return limit;
    }

    /** The inflated bytes the calls of the server are charged now, reservations included. */
    long held() {
        return held.get();
    }

    /**
     * Reserves the room an inflation may fill: what the server has left, at least {@code minimum} and at most
     * {@code wanted}. The caller {@linkplain #give gives back} what it does not keep, and what it keeps when its
     * call lets it go.
     */
    long reserve(long wanted, long minimum) {
        while (true) {
            long current = held.get();
            long grant = Math.clamp(limit - current, minimum, wanted);
            if (held.compareAndSet(current, current + grant)) return grant;
        }
    }

    /** Gives back {@code bytes} a {@link #reserve} granted and the inflation did not keep, or that a call held. */
    void give(long bytes) {
        if (bytes > 0) held.addAndGet(-bytes);
    }

    private static final class Holder {
        static final GrpcServerInflateBudget SHARED =
                new GrpcServerInflateBudget(limitFrom(System.getProperty(LIMIT_PROPERTY)));

        private Holder() {}
    }
}
