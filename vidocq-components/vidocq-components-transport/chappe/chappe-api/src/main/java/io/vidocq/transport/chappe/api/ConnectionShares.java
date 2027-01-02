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
package io.vidocq.transport.chappe.api;

/**
 * How the connections of the server are shared between the clients that hold many: the ceilings of the IPv6 prefixes
 * wider than the /64 of {@link ServerConfig#maxConnectionsPerAddress()}, and how the share of each client shrinks as
 * the server nears {@link ServerConfig#maxConnections()}.
 * <p>
 * A host with a routed IPv6 prefix shorter than /64 owns many /64 prefixes (256 in a /56, 65,536 in a /48), each with
 * its own {@code maxConnectionsPerAddress}: ten of them, or ten IPv4 addresses, take every slot of the server. So an
 * IPv6 client is also counted under its /56 and under its /48, each with its own ceiling, and none of them may
 * take a new connection past its ceiling. The ceilings of the address and of the two prefixes all shrink as the
 * number of connections the server handles nears its limit, so that the last slots are not left to whoever came
 * first.
 *
 * @param maxPerIpv6Prefix56 most connections the clients of one IPv6 /56 prefix hold together (default: {@value
 *     #DEFAULT_MAX_PER_IPV6_PREFIX_56}, two {@code maxConnectionsPerAddress}); {@link
 *     ServerConfig#UNLIMITED_CONNECTIONS} for no ceiling. It applies only when {@code maxConnectionsPerAddress} is a
 *     limit
 * @param maxPerIpv6Prefix48 most connections the clients of one IPv6 /48 prefix hold together (default: {@value
 *     #DEFAULT_MAX_PER_IPV6_PREFIX_48}, four {@code maxConnectionsPerAddress}); {@link
 *     ServerConfig#UNLIMITED_CONNECTIONS} for no ceiling
 * @param shrinkFromPercent the share of {@code maxConnections} the server holds before the ceilings start to shrink
 *     (default: {@value #DEFAULT_SHRINK_FROM_PERCENT}): past it they fall in a straight line, down to {@code
 *     floorPercent} of each at {@code maxConnections}. 100 never shrinks them. A client that holds more than the
 *     shrunk ceiling keeps what it has; it gets no more until it is under. Nothing shrinks when {@code maxConnections}
 *     has no limit
 * @param floorPercent what the ceilings fall to at {@code maxConnections}, as a percentage of each (default: {@value
 *     #DEFAULT_FLOOR_PERCENT}, so 100 connections per address of the default 1,000), never below one connection
 * @param evictIdle whether a server at {@code maxConnections} closes the HTTP/1.1 connection that has waited longest
 *     for its next request, instead of accepting no one until a connection ends (default: {@code true}). It looks for
 *     one every 50 ms while the server has no free slot, and closes one at a time. An HTTP/2 connection is never
 *     closed for it, whatever its streams; {@code false} restores the wait
 */
public record ConnectionShares(
        int maxPerIpv6Prefix56, int maxPerIpv6Prefix48, int shrinkFromPercent, int floorPercent, boolean evictIdle) {

    /** The shares with {@code evictIdle} at its default, {@code true}. */
    public ConnectionShares(int maxPerIpv6Prefix56, int maxPerIpv6Prefix48, int shrinkFromPercent, int floorPercent) {
        this(maxPerIpv6Prefix56, maxPerIpv6Prefix48, shrinkFromPercent, floorPercent, true);
    }

    /** The default ceiling of an IPv6 /56 prefix: twice {@value ServerConfig#DEFAULT_MAX_CONNECTIONS_PER_ADDRESS}. */
    public static final int DEFAULT_MAX_PER_IPV6_PREFIX_56 = 2_000;

    /** The default ceiling of an IPv6 /48 prefix: four times {@value ServerConfig#DEFAULT_MAX_CONNECTIONS_PER_ADDRESS}. */
    public static final int DEFAULT_MAX_PER_IPV6_PREFIX_48 = 4_000;

    /** The default {@code shrinkFromPercent}: three quarters of {@code maxConnections}. */
    public static final int DEFAULT_SHRINK_FROM_PERCENT = 75;

    /** The default {@code floorPercent}: a tenth of each ceiling. */
    public static final int DEFAULT_FLOOR_PERCENT = 10;

    /** The defaults above. */
    public static final ConnectionShares DEFAULT = new ConnectionShares(
            DEFAULT_MAX_PER_IPV6_PREFIX_56,
            DEFAULT_MAX_PER_IPV6_PREFIX_48,
            DEFAULT_SHRINK_FROM_PERCENT,
            DEFAULT_FLOOR_PERCENT,
            true);

    /**
     * Validates the components.
     *
     * @throws IllegalArgumentException when a ceiling is {@code 0} or below {@value
     *     ServerConfig#UNLIMITED_CONNECTIONS}, or a percentage is not from 1 to 100
     */
    public ConnectionShares {
        checkCeiling("maxPerIpv6Prefix56", maxPerIpv6Prefix56);
        checkCeiling("maxPerIpv6Prefix48", maxPerIpv6Prefix48);
        checkPercent("shrinkFromPercent", shrinkFromPercent);
        checkPercent("floorPercent", floorPercent);
    }

    private static void checkCeiling(String name, int ceiling) {
        if (ceiling == 0 || ceiling < ServerConfig.UNLIMITED_CONNECTIONS) {
            throw new IllegalArgumentException(name + " must be positive, or " + ServerConfig.UNLIMITED_CONNECTIONS
                    + " for no limit, got " + ceiling);
        }
    }

    private static void checkPercent(String name, int percent) {
        if (percent < 1 || percent > 100) {
            throw new IllegalArgumentException(name + " must be from 1 to 100, got " + percent);
        }
    }
}
