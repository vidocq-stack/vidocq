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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import io.vidocq.transport.chappe.api.ConnectionShares;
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
 *
 * <p>An IPv6 client is also counted under its /56 and its /48 prefixes, each against its own ceiling ({@link
 * ConnectionShares}): a host with a routed prefix wider than /64 owns many /64 prefixes, each with a share of its
 * own. And the three ceilings shrink as the connections taken near {@code max}: from {@code shrinkFromPercent} of
 * {@code max} on they fall in a straight line, down to {@code floorPercent} of each at {@code max}, so that the
 * last slots are not left to whoever came first (BUG-20270102-04). A client that holds more than a shrunk ceiling
 * keeps its connections and takes no more.
 */
final class ConnectionSlots {

    /** No address is exempt from the limit per address. */
    static final Predicate<InetAddress> NO_EXEMPTION = _ -> false;

    private final int max;
    private final int maxPerPeer;
    private final ConnectionShares shares;
    private final Predicate<InetAddress> exempt;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition freed = lock.newCondition();
    private int taken; // guarded by lock
    private final Map<Object, Integer> takenByPeer = new HashMap<>(); // guarded by lock
    private final Map<Prefix, Integer> takenByPrefix = new HashMap<>(); // guarded by lock

    /** An IPv6 prefix of {@code bits} bits: the high bits of the address, the others cleared. */
    private record Prefix(int bits, long high) {
        static Prefix of(long high64, int bits) {
            return new Prefix(bits, high64 & (-1L << (64 - bits)));
        }
    }

    /**
     * The key a connection is counted under: {@code address}, the key of its IPv4 address or IPv6 /64 prefix, and for
     * an IPv6 client its /56 and /48 prefixes. An opaque key for the accept loop.
     */
    private record Peer(Object address, Prefix prefix56, Prefix prefix48, InetAddress remote) {}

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
        this(max, maxPerPeer, exempt, ConnectionShares.DEFAULT);
    }

    /**
     * @param max the most slots taken at once; {@link ServerConfig#UNLIMITED_CONNECTIONS} for no limit
     * @param maxPerPeer the most slots one client address takes at once; {@link ServerConfig#UNLIMITED_CONNECTIONS}
     *     for no limit, which counts no address, and no prefix either
     * @param exempt the client addresses {@code maxPerPeer} does not apply to
     * @param shares the ceilings of the IPv6 /56 and /48 prefixes, and how the ceilings shrink near {@code max}
     */
    ConnectionSlots(int max, int maxPerPeer, Predicate<InetAddress> exempt, ConnectionShares shares) {
        this.max = max;
        this.maxPerPeer = maxPerPeer;
        this.exempt = exempt;
        this.shares = shares;
    }

    /**
     * The key a connection from {@code remote} is counted under: its IPv4 address, or its IPv6 /64 prefix, which one
     * host or one site usually holds whole, and for an IPv6 client its /56 and /48 prefixes too; {@code null} when the
     * address is unknown or exempt, which is counted against {@code max} only.
     */
    Object peerOf(InetSocketAddress remote) {
        if (remote == null || remote.getAddress() == null || exempt.test(remote.getAddress())) {
            return null;
        }
        Object address = OrphanedHandlers.peerOf(remote);
        if (address == null) {
            return null;
        }
        InetAddress ip = remote.getAddress();
        if (!(ip instanceof Inet6Address)) {
            return new Peer(address, null, null, ip);
        }
        byte[] b = ip.getAddress();
        long high = 0;
        for (int i = 0; i < 8; i++) high = (high << 8) | (b[i] & 0xFF);
        return new Peer(address, Prefix.of(high, 56), Prefix.of(high, 48), ip);
    }

    /**
     * What a {@code WARNING} names for a client at {@code remote}: its IPv4 address, or the /64 prefix of an IPv6 one
     * ({@code 2001:db8:1:2::/64}); {@code an unknown address} when there is none.
     */
    static String describe(InetSocketAddress remote) {
        return describe(remote == null ? null : remote.getAddress(), 64);
    }

    /** As {@link #describe(InetSocketAddress)}, the prefix of an IPv6 address of {@code bits} bits (16 to 64). */
    private static String describe(InetAddress address, int bits) {
        if (address == null) {
            return "an unknown address";
        }
        if (!(address instanceof Inet6Address)) {
            return address.getHostAddress();
        }
        byte[] b = address.getAddress();
        var prefix = new StringBuilder();
        int groups = (bits + 15) / 16;
        for (int i = 0; i < groups * 2; i += 2) {
            int group = ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF);
            if (bits < (i / 2 + 1) * 16) {
                group &= 0xFFFF << ((i / 2 + 1) * 16 - bits);
            }
            prefix.append(Integer.toHexString(group)).append(':');
        }
        return prefix.append(":/").append(bits).toString();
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
     * Waits for a slot to be free, for {@code millis} at most.
     *
     * @return whether a slot is free
     */
    boolean awaitFree(long millis) throws InterruptedException {
        long nanos = TimeUnit.MILLISECONDS.toNanos(millis);
        lock.lock();
        try {
            while (atLimit()) {
                if (nanos <= 0) return false;
                nanos = freed.awaitNanos(nanos);
            }
            return true;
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
                Peer key = asPeer(peer);
                if (blockedBy(key) != null) {
                    return false;
                }
                takenByPeer.merge(key.address(), 1, Integer::sum);
                if (key.prefix56() != null) {
                    takenByPrefix.merge(key.prefix56(), 1, Integer::sum);
                    takenByPrefix.merge(key.prefix48(), 1, Integer::sum);
                }
            }
            taken++;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** {@code peer} as the key {@link #peerOf} built; any other object is the key of an address alone. */
    private static Peer asPeer(Object peer) {
        return peer instanceof Peer key ? key : new Peer(peer, null, null, null);
    }

    /**
     * The ceiling that {@code peer} holds its share of, or {@code null} when it may take a connection: its address
     * against {@code maxConnectionsPerAddress}, then its /56 and /48 prefixes; each as shrunk by the connections taken.
     * Under the lock.
     */
    private Object blockedBy(Peer peer) {
        if (takenByPeer.getOrDefault(peer.address(), 0) >= shrunk(maxPerPeer)) {
            return peer.address();
        }
        if (peer.prefix56() != null) {
            if (exceeds(peer.prefix56(), shares.maxPerIpv6Prefix56())) return peer.prefix56();
            if (exceeds(peer.prefix48(), shares.maxPerIpv6Prefix48())) return peer.prefix48();
        }
        return null;
    }

    private boolean exceeds(Prefix prefix, int ceiling) {
        return ceiling != ServerConfig.UNLIMITED_CONNECTIONS
                && takenByPrefix.getOrDefault(prefix, 0) >= shrunk(ceiling);
    }

    /**
     * {@code ceiling} as it is now: whole until the connections taken pass {@code shrinkFromPercent} of {@code max},
     * then falling in a straight line to {@code floorPercent} of it at {@code max}, never below one. Under the lock.
     */
    private int shrunk(int ceiling) {
        if (max == ServerConfig.UNLIMITED_CONNECTIONS || shares.shrinkFromPercent() >= 100) {
            return ceiling;
        }
        long knee = (long) max * shares.shrinkFromPercent() / 100;
        if (taken <= knee) {
            return ceiling;
        }
        long floor = Math.max(1, (long) ceiling * shares.floorPercent() / 100);
        long span = Math.max(1, max - knee);
        long scaled = (long) ceiling * Math.max(0, max - taken) / span;
        return (int) Math.clamp(scaled, floor, ceiling);
    }

    /** The most connections one client address may take now: {@code maxConnectionsPerAddress}, as shrunk. */
    int limitPerAddress() {
        lock.lock();
        try {
            return shrunk(maxPerPeer);
        } finally {
            lock.unlock();
        }
    }

    /**
     * What a {@code WARNING} says about the refusal of a connection of {@code peer}: the ceiling it holds, and the
     * client it counts, as {@code maxConnectionsPerAddress reached (1000) by 2001:db8:1:2::/64}. {@code null} when
     * {@code peer} holds no ceiling now.
     */
    String limitReached(Object peer) {
        lock.lock();
        try {
            if (peer == null) {
                return null;
            }
            Peer key = asPeer(peer);
            Object blocked = blockedBy(key);
            if (blocked == null) {
                return null;
            }
            if (blocked instanceof Prefix prefix) {
                boolean narrow = prefix.bits() == 56;
                return (narrow ? "maxConnectionsPerIpv6Prefix56" : "maxConnectionsPerIpv6Prefix48") + " reached ("
                        + shrunk(narrow ? shares.maxPerIpv6Prefix56() : shares.maxPerIpv6Prefix48()) + ") by "
                        + describe(key.remote(), prefix.bits());
            }
            return "maxConnectionsPerAddress reached (" + shrunk(maxPerPeer) + ") by " + describe(key.remote(), 64);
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
                Peer key = asPeer(peer);
                takenByPeer.computeIfPresent(key.address(), (_, held) -> held > 1 ? held - 1 : null);
                if (key.prefix56() != null) {
                    takenByPrefix.computeIfPresent(key.prefix56(), (_, held) -> held > 1 ? held - 1 : null);
                    takenByPrefix.computeIfPresent(key.prefix48(), (_, held) -> held > 1 ? held - 1 : null);
                }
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
            return takenByPeer.getOrDefault(asPeer(peer).address(), 0);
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
