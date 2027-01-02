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
package io.vidocq.transport.chappe.api.settings;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Optional;

import io.vidocq.transport.chappe.api.ConnectionShares;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.ServerConfig;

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
 *   <li>{@value #MAX_CONNECTIONS_PER_IPV6_PREFIX_56_KEY} and {@value #MAX_CONNECTIONS_PER_IPV6_PREFIX_48_KEY} — the
 *       most connections the clients of one IPv6 /56 or /48 prefix hold together (Chappe's defaults, 2,000 and
 *       4,000), as a host that owns such a prefix owns as many /64 prefixes, each with its own share; {@code -1} for
 *       no ceiling;</li>
 *   <li>{@value #CONNECTION_SHARE_SHRINK_FROM_PERCENT_KEY} and {@value #CONNECTION_SHARE_FLOOR_PERCENT_KEY} — from
 *       what share of {@code http.max-connections} held (Chappe's default, 75 %) the three ceilings above fall in a
 *       straight line, and down to what percentage of each at the limit (Chappe's default, 10 %); 100 for the first
 *       never shrinks them;</li>
 *   <li>{@value #EVICT_IDLE_CONNECTIONS_KEY} — whether a listener at its connection limit closes the HTTP/1.1
 *       connection that has waited longest for its next request, instead of accepting no one until a connection ends
 *       ({@code true}, Chappe's default; {@code false} to only wait);</li>
 *   <li>{@value #STREAM_IDLE_TIMEOUT_KEY} — how long a gRPC call over HTTP/2 may wait for its client's next message
 *       while no data moves on its stream either way, ISO-8601 ({@code PT5M}, Chappe's default); {@code PT0S} for no
 *       bound;</li>
 *   <li>{@value #HTTP2_CONNECTION_WINDOW_KEY} — the HTTP/2 receive window of a connection in bytes: how much request
 *       body a client may send on all its streams before the application reads it (Chappe's default, 1 MiB);</li>
 *   <li>{@value #HTTP2_STREAM_WINDOW_KEY} — the HTTP/2 receive window of each stream in bytes, announced as {@code
 *       SETTINGS_INITIAL_WINDOW_SIZE} (Chappe's default, 512 KiB). Each window is from 65,535 to 2,147,483,647, and
 *       the stream window is at most the connection window;</li>
 *   <li>{@value #MAX_OPEN_FILES_KEY} — the most files a listener's server holds open at once to send them, a
 *       handler's file counting from its opening to the end of its body (Chappe's default, 256); a request past it gets
 *       {@code 503}; {@code -1} for no limit. Each HTTP/2 connection also holds 16 of them at most.</li>
 * </ul>
 * Read before any server starts, so that a mistake fails the boot with nothing listening.
 */
record ServerLimits(
        int maxConnections,
        Duration streamIdleTimeout,
        int maxConnectionsPerAddress,
        int http2ConnectionWindow,
        int http2StreamWindow,
        ConnectionShares connectionShares,
        int maxOpenFiles) {

    static final String MAX_CONNECTIONS_PER_IPV6_PREFIX_56_KEY = "http.max-connections-per-ipv6-prefix-56";
    static final String MAX_CONNECTIONS_PER_IPV6_PREFIX_48_KEY = "http.max-connections-per-ipv6-prefix-48";
    static final String CONNECTION_SHARE_SHRINK_FROM_PERCENT_KEY = "http.connection-share-shrink-from-percent";
    static final String CONNECTION_SHARE_FLOOR_PERCENT_KEY = "http.connection-share-floor-percent";
    static final String EVICT_IDLE_CONNECTIONS_KEY = "http.evict-idle-connections";
    static final String MAX_CONNECTIONS_KEY = "http.max-connections";
    static final String MAX_CONNECTIONS_PER_ADDRESS_KEY = "http.max-connections-per-address";
    static final String STREAM_IDLE_TIMEOUT_KEY = "http.stream-idle-timeout";
    static final String HTTP2_CONNECTION_WINDOW_KEY = "http.http2-connection-window";
    static final String HTTP2_STREAM_WINDOW_KEY = "http.http2-stream-window";
    static final String MAX_OPEN_FILES_KEY = "http.max-open-files";

    /** Chappe's defaults. */
    static final ServerLimits DEFAULTS = new ServerLimits(
            ServerConfig.DEFAULT.maxConnections(),
            ServerConfig.DEFAULT.streamIdleTimeout(),
            ServerConfig.DEFAULT.maxConnectionsPerAddress(),
            ServerConfig.DEFAULT.http2ConnectionWindow(),
            ServerConfig.DEFAULT.http2StreamWindow(),
            ServerConfig.DEFAULT.connectionShares(),
            ServerConfig.DEFAULT.maxOpenFiles());

    /**
     * Reads {@value #MAX_CONNECTIONS_KEY}, {@value #MAX_CONNECTIONS_PER_ADDRESS_KEY}, {@value
     * #STREAM_IDLE_TIMEOUT_KEY}, {@value #HTTP2_CONNECTION_WINDOW_KEY}, {@value #HTTP2_STREAM_WINDOW_KEY} and
     * {@value #MAX_OPEN_FILES_KEY}; an unset key keeps Chappe's default.
     *
     * @throws IllegalArgumentException when a value does not parse, a connection or open file limit is {@code 0} or below
     *         {@code -1}, a window is out of its range, or the stream window exceeds the connection window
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
        int connectionWindow = value(settings, HTTP2_CONNECTION_WINDOW_KEY)
                .map(raw -> http2Window(settings.name(HTTP2_CONNECTION_WINDOW_KEY), raw))
                .orElse(DEFAULTS.http2ConnectionWindow());
        int streamWindow = value(settings, HTTP2_STREAM_WINDOW_KEY)
                .map(raw -> http2Window(settings.name(HTTP2_STREAM_WINDOW_KEY), raw))
                .orElse(DEFAULTS.http2StreamWindow());
        int openFiles = value(settings, MAX_OPEN_FILES_KEY)
                .map(raw -> openFileLimit(settings.name(MAX_OPEN_FILES_KEY), raw))
                .orElse(DEFAULTS.maxOpenFiles());
        if (streamWindow > connectionWindow) {
            throw new IllegalArgumentException(settings.name(HTTP2_STREAM_WINDOW_KEY) + " (" + streamWindow
                    + ") must not exceed " + settings.name(HTTP2_CONNECTION_WINDOW_KEY) + " (" + connectionWindow
                    + "): set both");
        }
        return new ServerLimits(max, idle, perAddress, connectionWindow, streamWindow, shares(settings), openFiles);
    }

    /** The shares of the connections the settings give: each unset key keeps Chappe's default. */
    private static ConnectionShares shares(ChappeSettings settings) {
        ConnectionShares defaults = DEFAULTS.connectionShares();
        int prefix56 = value(settings, MAX_CONNECTIONS_PER_IPV6_PREFIX_56_KEY)
                .map(raw -> connectionLimit(settings.name(MAX_CONNECTIONS_PER_IPV6_PREFIX_56_KEY), raw))
                .orElse(defaults.maxPerIpv6Prefix56());
        int prefix48 = value(settings, MAX_CONNECTIONS_PER_IPV6_PREFIX_48_KEY)
                .map(raw -> connectionLimit(settings.name(MAX_CONNECTIONS_PER_IPV6_PREFIX_48_KEY), raw))
                .orElse(defaults.maxPerIpv6Prefix48());
        int shrinkFrom = value(settings, CONNECTION_SHARE_SHRINK_FROM_PERCENT_KEY)
                .map(raw -> percent(settings.name(CONNECTION_SHARE_SHRINK_FROM_PERCENT_KEY), raw))
                .orElse(defaults.shrinkFromPercent());
        int floor = value(settings, CONNECTION_SHARE_FLOOR_PERCENT_KEY)
                .map(raw -> percent(settings.name(CONNECTION_SHARE_FLOOR_PERCENT_KEY), raw))
                .orElse(defaults.floorPercent());
        boolean evictIdle = value(settings, EVICT_IDLE_CONNECTIONS_KEY)
                .map(raw -> bool(settings.name(EVICT_IDLE_CONNECTIONS_KEY), raw))
                .orElse(defaults.evictIdle());
        return new ConnectionShares(prefix56, prefix48, shrinkFrom, floor, evictIdle);
    }

    private static boolean bool(String key, String raw) {
        return switch (raw.toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " is true or false, got '" + raw + "'");
        };
    }

    private static int percent(String key, String raw) {
        try {
            int percent = Integer.parseInt(raw);
            if (percent >= 1 && percent <= 100) return percent;
        } catch (NumberFormatException _) {
            // reported below
        }
        throw new IllegalArgumentException(key + " is a percentage from 1 to 100, got '" + raw + "'");
    }

    /** Sets these limits on {@code builder}. */
    Server.Builder applyTo(Server.Builder builder) {
        return builder.maxConnections(maxConnections)
                .maxConnectionsPerAddress(maxConnectionsPerAddress)
                .streamIdleTimeout(streamIdleTimeout)
                .http2ConnectionWindow(http2ConnectionWindow)
                .http2StreamWindow(http2StreamWindow)
                .connectionShares(connectionShares)
                .maxOpenFiles(maxOpenFiles);
    }

    private static Optional<String> value(ChappeSettings settings, String key) {
        return TlsMaterial.value(settings, key);
    }

    private static int connectionLimit(String key, String raw) {
        return limit(key, raw, "connections");
    }

    private static int openFileLimit(String key, String raw) {
        return limit(key, raw, "open files");
    }

    /** A positive number, or {@value ServerConfig#UNLIMITED_CONNECTIONS} for no limit, of {@code things}. */
    private static int limit(String key, String raw, String things) {
        int max;
        try {
            max = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw notAMaximum(key, raw, things, e);
        }
        if (max == 0 || max < ServerConfig.UNLIMITED_CONNECTIONS) throw notAMaximum(key, raw, things, null);
        return max;
    }

    private static int http2Window(String key, String raw) {
        int window;
        try {
            window = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw notAWindow(key, raw, e);
        }
        if (window < ServerConfig.MIN_HTTP2_WINDOW) throw notAWindow(key, raw, null);
        return window;
    }

    private static IllegalArgumentException notAWindow(String key, String raw, NumberFormatException cause) {
        return new IllegalArgumentException(
                key + " is a number of bytes from " + ServerConfig.MIN_HTTP2_WINDOW + " to "
                        + ServerConfig.MAX_HTTP2_WINDOW + ", got '" + raw + "'",
                cause);
    }

    private static IllegalArgumentException notAMaximum(
            String key, String raw, String things, NumberFormatException cause) {
        return new IllegalArgumentException(
                key + " is a positive number of " + things + ", or -1 for no limit, got '" + raw + "'", cause);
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
