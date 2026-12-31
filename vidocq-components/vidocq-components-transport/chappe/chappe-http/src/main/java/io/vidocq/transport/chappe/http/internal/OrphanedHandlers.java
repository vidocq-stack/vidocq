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

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The stream handlers still running after their HTTP/2 connection ended, counted by peer: one
 * instance per server, shared by its connections (BUG-20261204-02). Exported to
 * {@code io.vidocq.transport.chappe.core} alone: not an API.
 *
 * <p>A handler is application code: the end of its connection cancels its stream, which fails its
 * body reads and its writes, but nothing interrupts it. Each connection runs at most
 * SETTINGS_MAX_CONCURRENT_STREAMS handlers; without this ledger a peer that closed its connection
 * and opened another started again from zero, and kept as many handlers running as it liked. A
 * connection that ends with handlers running charges them here to its peer, until each returns.
 * Past an allowance, by default one connection's worth, each of them takes a place from every
 * connection of that peer.
 *
 * <p>A peer is its IP address; an IPv6 peer is its /64 prefix, which one host or one site usually
 * holds whole. The system property {@value #ALLOWANCE_PROPERTY}, read when the ledger is created
 * (when the server is built, at run time: never frozen into an ahead-of-time image), sets the
 * allowance: a number of handlers (zero or more), or {@code off} to charge nothing. Clients behind
 * one proxy share its address, and so its charge: raise the allowance, or turn it off, for a server
 * that only a proxy reaches. Thread-safe.
 */
public final class OrphanedHandlers {

    /** The system property that sets the allowance per peer, or turns the charge off. */
    public static final String ALLOWANCE_PROPERTY = "io.vidocq.chappe.http2.orphanedHandlersPerPeer";

    private static final System.Logger LOG = System.getLogger(OrphanedHandlers.class.getName());

    /** The allowance when it is not set: SETTINGS_MAX_CONCURRENT_STREAMS of the connection. */
    private static final int CONNECTION_LIMIT = -1;

    /** IPv6 peers are grouped by their /64 prefix: the high 64 bits of the address. */
    private record Ipv6Prefix(long high) {}

    private final ConcurrentHashMap<Object, Integer> byPeer = new ConcurrentHashMap<>();

    private final boolean enabled;

    /** The handlers a peer may leave running for free; {@link #CONNECTION_LIMIT}: one connection's worth. */
    private final int allowance;

    /** Creates an empty ledger, for one server, with the allowance {@value #ALLOWANCE_PROPERTY} sets. */
    public OrphanedHandlers() {
        this(System.getProperty(ALLOWANCE_PROPERTY));
    }

    /**
     * Creates an empty ledger with the allowance {@code setting} gives: {@code null} or blank for
     * one connection's worth, {@code off} to charge nothing, or a number of handlers. Any other value
     * is reported and leaves the default.
     */
    OrphanedHandlers(String setting) {
        String value = setting == null ? "" : setting.strip().toLowerCase(Locale.ROOT);
        this.enabled = !"off".equals(value);
        this.allowance = enabled ? parseAllowance(value, setting) : CONNECTION_LIMIT;
    }

    private static int parseAllowance(String value, String setting) {
        if (value.isEmpty()) return CONNECTION_LIMIT;
        try {
            int parsed = Integer.parseInt(value);
            if (parsed >= 0) return parsed;
        } catch (NumberFormatException _) {
            // reported below
        }
        LOG.log(
                System.Logger.Level.WARNING,
                "Ignoring " + ALLOWANCE_PROPERTY + "=" + setting
                        + ": expected a number of handlers (0 or more) or off");
        return CONNECTION_LIMIT;
    }

    /**
     * The key of the peer at {@code remote}: its IPv4 address, or its IPv6 /64 prefix; {@code null}
     * when the address is unknown, for which nothing is counted.
     */
    public static Object peerOf(InetSocketAddress remote) {
        if (remote == null) return null;
        InetAddress address = remote.getAddress();
        if (address instanceof Inet4Address) return address;
        if (address instanceof Inet6Address) {
            byte[] bytes = address.getAddress();
            long high = 0;
            for (int i = 0; i < 8; i++) high = (high << 8) | (bytes[i] & 0xFF);
            return new Ipv6Prefix(high);
        }
        return null;
    }

    /** Charges {@code peer} with {@code handlers} handlers whose connection ended. */
    public void charge(Object peer, int handlers) {
        if (!enabled || peer == null || handlers <= 0) return;
        byPeer.merge(peer, handlers, Integer::sum);
    }

    /** One handler {@code peer} was charged with returned. */
    public void release(Object peer) {
        if (peer == null) return;
        byPeer.computeIfPresent(peer, (_, count) -> count > 1 ? count - 1 : null);
    }

    /** How many handlers of {@code peer} still run after their connection ended. */
    public int count(Object peer) {
        return peer == null ? 0 : byPeer.getOrDefault(peer, 0);
    }

    /**
     * How many places {@code peer}'s handlers that outlived their connection take from each of its
     * connections: those past the allowance, which is {@code connectionLimit} unless set.
     */
    public int placesTaken(Object peer, int connectionLimit) {
        if (!enabled) return 0;
        int free = allowance == CONNECTION_LIMIT ? connectionLimit : allowance;
        return Math.max(0, count(peer) - free);
    }
}
