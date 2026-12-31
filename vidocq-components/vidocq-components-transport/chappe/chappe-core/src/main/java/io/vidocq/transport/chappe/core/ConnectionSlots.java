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
package io.vidocq.transport.chappe.core;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.internal.OrphanedHandlers;

/**
 * The connections a server handles at once, against {@code maxConnections} (BUG-20261210-81) and, for each client
 * address, against {@code maxConnectionsPerAddress} (BUG-20261216-21). The accept loop, the only thread that takes a
 * slot, waits for a free one before it calls {@code accept()}, and takes it once a connection came, unless that
 * connection's address holds its share already; the connection gives it back once, when it is closed, or the loop
 * does when it does not hand the connection over (a failed setup, a refused dispatch). The count is the connections
 * accepted and not yet closed, exactly.
 *
 * <p>A client address is its {@linkplain #peerOf key}: an IPv4 address, or an IPv6 /64 prefix. An address leaves the
 * count with its last connection, so the count holds no more addresses than connections. The addresses of the
 * exemption, the reverse proxies in front of the server, are counted against {@code max} only.
 */
final class ConnectionSlots {

    /** No address is exempt from the limit per address. */
    static final Predicate<InetAddress> NO_EXEMPTION = _ -> false;

    private final int max;
    private final int maxPerPeer;
    private final Predicate<InetAddress> exempt;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition freed = lock.newCondition();
    private int taken; // guarded by lock
    private final Map<Object, Integer> takenByPeer = new HashMap<>(); // guarded by lock

    /** @param max the most slots taken at once; {@link ServerConfig#UNLIMITED_CONNECTIONS} for no limit */
    ConnectionSlots(int max) {
        this(max, ServerConfig.UNLIMITED_CONNECTIONS, NO_EXEMPTION);
    }

    /**
     * @param max the most slots taken at once; {@link ServerConfig#UNLIMITED_CONNECTIONS} for no limit
     * @param maxPerPeer the most slots one client address takes at once; {@link ServerConfig#UNLIMITED_CONNECTIONS}
     *     for no limit, which counts no address
     * @param exempt the client addresses {@code maxPerPeer} does not apply to
     */
    ConnectionSlots(int max, int maxPerPeer, Predicate<InetAddress> exempt) {
        this.max = max;
        this.maxPerPeer = maxPerPeer;
        this.exempt = exempt;
    }

    /**
     * The key a connection from {@code remote} is counted under: its IPv4 address, or its IPv6 /64 prefix, which one
     * host or one site usually holds whole; {@code null} when the address is unknown or exempt, which is counted
     * against {@code max} only.
     */
    Object peerOf(InetSocketAddress remote) {
        if (remote == null || remote.getAddress() == null || exempt.test(remote.getAddress())) {
            return null;
        }
        return OrphanedHandlers.peerOf(remote);
    }

    /**
     * What a {@code WARNING} names for a client at {@code remote}: its IPv4 address, or the /64 prefix of an IPv6 one
     * ({@code 2001:db8:1:2::/64}); {@code an unknown address} when there is none.
     */
    static String describe(InetSocketAddress remote) {
        InetAddress address = remote == null ? null : remote.getAddress();
        if (address == null) {
            return "an unknown address";
        }
        if (!(address instanceof Inet6Address)) {
            return address.getHostAddress();
        }
        byte[] b = address.getAddress();
        var prefix = new StringBuilder();
        for (int i = 0; i < 8; i += 2) {
            prefix.append(Integer.toHexString(((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF)))
                    .append(':');
        }
        return prefix.append(":/64").toString();
    }

    /** The limit; {@link ServerConfig#UNLIMITED_CONNECTIONS} when there is none. */
    int max() {
        return max;
    }

    /** The limit per client address; {@link ServerConfig#UNLIMITED_CONNECTIONS} when there is none. */
    int maxPerPeer() {
        return maxPerPeer;
    }

    /** Whether a slot is free now. */
    boolean free() {
        lock.lock();
        try {
            return !atLimit();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits for a slot to be free. With a single thread taking slots, the slot is still free when it takes it: the
     * others only give slots back.
     */
    void awaitFree() throws InterruptedException {
        lock.lock();
        try {
            while (atLimit()) {
                freed.await();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Takes a slot for a connection accepted from {@code peer}, whether or not one is free, unless {@code peer} holds
     * {@code maxPerPeer} slots already.
     *
     * @param peer the key of its client address ({@link #peerOf}); {@code null} when it is unknown
     * @return whether the slot was taken; on {@code false} nothing was
     */
    boolean tryTake(Object peer) {
        lock.lock();
        try {
            if (countsPeers() && peer != null) {
                int held = takenByPeer.getOrDefault(peer, 0);
                if (held >= maxPerPeer) {
                    return false;
                }
                takenByPeer.put(peer, held + 1);
            }
            taken++;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Gives back a slot taken for a connection from {@code peer}; {@code null} when its address is unknown. */
    void giveBack(Object peer) {
        lock.lock();
        try {
            if (taken > 0) taken--;
            if (peer != null) {
                takenByPeer.computeIfPresent(peer, (_, held) -> held > 1 ? held - 1 : null);
            }
            freed.signal();
        } finally {
            lock.unlock();
        }
    }

    /** The slots taken now: the connections accepted and not yet closed. */
    int taken() {
        lock.lock();
        try {
            return taken;
        } finally {
            lock.unlock();
        }
    }

    /** The slots {@code peer} holds now; always 0 when there is no limit per address. */
    int taken(Object peer) {
        lock.lock();
        try {
            return takenByPeer.getOrDefault(peer, 0);
        } finally {
            lock.unlock();
        }
    }

    /** The client addresses that hold a slot now, as counted against {@code maxPerPeer}. */
    int addressesCounted() {
        lock.lock();
        try {
            return takenByPeer.size();
        } finally {
            lock.unlock();
        }
    }

    /** Whether a thread waits for a free slot now. */
    boolean awaited() {
        lock.lock();
        try {
            return lock.hasWaiters(freed);
        } finally {
            lock.unlock();
        }
    }

    private boolean atLimit() {
        return max != ServerConfig.UNLIMITED_CONNECTIONS && taken >= max;
    }

    private boolean countsPeers() {
        return maxPerPeer != ServerConfig.UNLIMITED_CONNECTIONS;
    }
}
