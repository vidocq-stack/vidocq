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
package io.vidocq.transport.chappe.http.internal;

/**
 * A token bucket of what a peer may make the server do for nothing in return: {@code burst} tokens, refilled at {@code
 * perSecond} up to {@code burst}. Each costly act of the peer takes one; a peer with none left is abusive. The HTTP/2
 * connection keeps three (RFC 9113 §10.5), a WebSocket connection one for the pings of its peer (BUG-20261210-73):
 * one class, so that both keep in step (BUG-20261210-146). Not thread-safe: the reading thread of the connection alone
 * uses it.
 */
public final class PeerBudget {

    private final double burst;
    private final double perNano;
    private double tokens;
    private long refilledAt;

    /** A full bucket of {@code burst} tokens, refilled at {@code perSecond}. */
    public PeerBudget(int burst, int perSecond) {
        this.burst = burst;
        this.perNano = perSecond / 1e9;
        this.tokens = burst;
        this.refilledAt = System.nanoTime();
    }

    /** Takes one token: {@code false}, and nothing taken, when none is left. */
    public boolean take() {
        long now = System.nanoTime();
        tokens = Math.min(burst, tokens + (now - refilledAt) * perNano);
        refilledAt = now;
        if (tokens < 1) return false;
        tokens -= 1;
        return true;
    }
}
