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

import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpExchange;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.WebApplicationException;

/**
 * What one request reserved in the {@link RequestEntityBudget}: the bytes of its entity Cassini keeps, given back
 * together when the request ends ({@link RequestCompletion}).
 */
final class EntityLease {

    /** The exchange attribute that holds the lease of the request. */
    private static final String ATTRIBUTE = "io.vidocq.cassini.entityLease";
    /** RFC 9110 §15.5.14 Content Too Large. */
    private static final int CONTENT_TOO_LARGE = 413;
    /** What a client is told to wait before it tries again, in seconds. */
    private static final long RETRY_AFTER_SECONDS = 1;

    private final RequestEntityBudget budget;
    private final Object peer;
    private long reserved;

    private EntityLease(RequestEntityBudget budget, Object peer) {
        this.budget = budget;
        this.peer = peer;
    }

    /** The lease of {@code request}, made on first use and given back at its end; {@code null} when nothing is counted. */
    static EntityLease of(CassiniHttpExchange request) {
        RequestEntityBudget budget = RequestEntityBudget.shared();
        if (!budget.enabled()) return null;
        Object existing = request.getAttribute(ATTRIBUTE);
        if (existing instanceof EntityLease lease) return lease;
        EntityLease lease = new EntityLease(budget, RequestEntityBudget.peerOf(request.remoteAddress()));
        request.setAttribute(ATTRIBUTE, lease);
        RequestCompletion.release(request, lease::giveBack);
        return lease;
    }

    /**
     * Reserves {@code bytes} more for the entity of the request.
     *
     * @throws WebApplicationException {@code 503} when the server has no room left, {@code 413} when the client address
     *                                 holds its share
     */
    void reserve(long bytes) {
        if (bytes <= 0) return;
        switch (budget.reserve(peer, bytes)) {
            case GRANTED -> {
                synchronized (this) {
                    reserved += bytes;
                }
            }
            case SERVER_FULL -> throw new ServiceUnavailableException(
                    "The server holds the request entities it can hold: try again", RETRY_AFTER_SECONDS);
            case PEER_FULL -> throw new WebApplicationException(
                    "The request entities this address has in flight are as large as it may have", CONTENT_TOO_LARGE);
        }
    }

    /** Gives back {@code bytes} the request reserved and does not keep. */
    void give(long bytes) {
        long given;
        synchronized (this) {
            given = Math.min(bytes, reserved);
            reserved -= given;
        }
        budget.give(peer, given);
    }

    private void giveBack() {
        long all;
        synchronized (this) {
            all = reserved;
            reserved = 0;
        }
        budget.give(peer, all);
    }
}
