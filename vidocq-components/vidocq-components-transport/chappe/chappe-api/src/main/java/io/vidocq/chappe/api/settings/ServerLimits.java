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
package io.vidocq.chappe.api.settings;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Optional;

import io.vidocq.chappe.api.Server;
import io.vidocq.chappe.api.ServerConfig;

/**
 * The limits every listener's Chappe server applies, each listener on its own (BUG-20261210-81, BUG-20261210-84,
 * BUG-20261216-21):
 * <ul>
 *   <li>{@value #MAX_CONNECTIONS_KEY} — the most connections a listener handles at once (Chappe's default,
 *       10,000); {@code -1} for no limit;</li>
 *   <li>{@value #MAX_CONNECTIONS_PER_ADDRESS_KEY} — the most connections one client address holds on a listener at
 *       once (Chappe's default, 1,000), so that one host cannot take every connection of the listener; {@code -1} for
 *       no limit. On a listener that trusts proxies ({@code http.proxy.trusted}), the trusted proxies are exempt
 *       from it, the address of a proxy carrying every client it forwards, and every other client keeps it;</li>
 *   <li>{@value #STREAM_IDLE_TIMEOUT_KEY} — how long a gRPC call over HTTP/2 may wait for its client's next message
 *       while no data moves on its stream either way, ISO-8601 ({@code PT5M}, Chappe's default); {@code PT0S} for no
 *       bound.</li>
 * </ul>
 * Read before any server starts, so that a mistake fails the boot with nothing listening.
 */
record ServerLimits(int maxConnections, Duration streamIdleTimeout, int maxConnectionsPerAddress) {

    static final String MAX_CONNECTIONS_KEY = "http.max-connections";
    static final String MAX_CONNECTIONS_PER_ADDRESS_KEY = "http.max-connections-per-address";
    static final String STREAM_IDLE_TIMEOUT_KEY = "http.stream-idle-timeout";

    /** Chappe's defaults. */
    static final ServerLimits DEFAULTS = new ServerLimits(
            ServerConfig.DEFAULT.maxConnections(),
            ServerConfig.DEFAULT.streamIdleTimeout(),
            ServerConfig.DEFAULT.maxConnectionsPerAddress());

    /**
     * Reads {@value #MAX_CONNECTIONS_KEY}, {@value #MAX_CONNECTIONS_PER_ADDRESS_KEY} and {@value
     * #STREAM_IDLE_TIMEOUT_KEY}; an unset key keeps Chappe's default.
     *
     * @throws IllegalArgumentException when a value does not parse, or a connection limit is {@code 0} or below
     *         {@code -1}
     */
    static ServerLimits from(ChappeSettings settings) {
        int max = value(settings, MAX_CONNECTIONS_KEY)
                .map(raw -> connectionLimit(settings.name(MAX_CONNECTIONS_KEY), raw))
                .orElse(DEFAULTS.maxConnections());
        int perAddress = value(settings, MAX_CONNECTIONS_PER_ADDRESS_KEY)
                .map(raw -> connectionLimit(settings.name(MAX_CONNECTIONS_PER_ADDRESS_KEY), raw))
                .orElse(DEFAULTS.maxConnectionsPerAddress());
        Duration idle = value(settings, STREAM_IDLE_TIMEOUT_KEY)
                .map(raw -> streamIdleTimeout(settings.name(STREAM_IDLE_TIMEOUT_KEY), raw))
                .orElse(DEFAULTS.streamIdleTimeout());
        return new ServerLimits(max, idle, perAddress);
    }

    /** Sets these limits on {@code builder}. */
    Server.Builder applyTo(Server.Builder builder) {
        return builder.maxConnections(maxConnections)
                .maxConnectionsPerAddress(maxConnectionsPerAddress)
                .streamIdleTimeout(streamIdleTimeout);
    }

    private static Optional<String> value(ChappeSettings settings, String key) {
        return TlsMaterial.value(settings, key);
    }

    private static int connectionLimit(String key, String raw) {
        int max;
        try {
            max = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw notAMaximum(key, raw, e);
        }
        if (max == 0 || max < ServerConfig.UNLIMITED_CONNECTIONS) throw notAMaximum(key, raw, null);
        return max;
    }

    private static IllegalArgumentException notAMaximum(String key, String raw, NumberFormatException cause) {
        return new IllegalArgumentException(
                key + " is a positive number of connections, or -1 for no limit, got '" + raw + "'", cause);
    }

    private static Duration streamIdleTimeout(String key, String raw) {
        try {
            return Duration.parse(raw);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(
                    key + " is an ISO-8601 duration such as PT5M, or" + " PT0S for no bound, got '" + raw + "'", e);
        }
    }
}
