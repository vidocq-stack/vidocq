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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The HTTP/2 receive windows of {@link ServerConfig}: their defaults (1 MiB for a connection, 512 KiB for a stream),
 * the range RFC 9113 §6.9.1 gives a window, the refusal of a stream window wider than its connection's, and the
 * constructor of the previous release, which gets the defaults.
 */
class ServerConfigHttp2WindowsTest {

    private static ServerConfig withWindows(int connectionWindow, int streamWindow) {
        var d = ServerConfig.DEFAULT;
        return new ServerConfig(
                d.host(),
                d.port(),
                d.backlog(),
                d.readTimeout(),
                d.writeTimeout(),
                d.idleTimeout(),
                d.maxRequestSize(),
                d.maxHeaderSize(),
                d.maxDrainSize(),
                null,
                ClientAuth.NONE,
                d.alpnProtocols(),
                d.shutdownGracePeriod(),
                false,
                d.maxConnections(),
                d.streamIdleTimeout(),
                d.maxConnectionsPerAddress(),
                connectionWindow,
                streamWindow);
    }

    @Test
    void theDefaultsAreOneMebibyteAndHalfAMebibyte() {
        assertEquals(1_048_576, ServerConfig.DEFAULT_HTTP2_CONNECTION_WINDOW);
        assertEquals(524_288, ServerConfig.DEFAULT_HTTP2_STREAM_WINDOW);
        assertEquals(1_048_576, ServerConfig.DEFAULT.http2ConnectionWindow());
        assertEquals(524_288, ServerConfig.DEFAULT.http2StreamWindow());
    }

    @Test
    void theRangeIsTheOneOfRfc9113() {
        assertEquals(65_535, ServerConfig.MIN_HTTP2_WINDOW);
        assertEquals(Integer.MAX_VALUE, ServerConfig.MAX_HTTP2_WINDOW);
    }

    @Test
    void theConstructorOfThePreviousReleaseGivesTheDefaults() {
        var d = ServerConfig.DEFAULT;
        var previous = new ServerConfig(
                d.host(),
                d.port(),
                d.backlog(),
                d.readTimeout(),
                d.writeTimeout(),
                d.idleTimeout(),
                d.maxRequestSize(),
                d.maxHeaderSize(),
                d.maxDrainSize(),
                null,
                ClientAuth.NONE,
                d.alpnProtocols(),
                d.shutdownGracePeriod(),
                false,
                20,
                Duration.ofSeconds(7),
                5);

        assertEquals(5, previous.maxConnectionsPerAddress());
        assertEquals(ServerConfig.DEFAULT_HTTP2_CONNECTION_WINDOW, previous.http2ConnectionWindow());
        assertEquals(ServerConfig.DEFAULT_HTTP2_STREAM_WINDOW, previous.http2StreamWindow());
    }

    @Test
    void theBoundsAreAccepted() {
        var smallest = withWindows(65_535, 65_535);
        var widest = withWindows(Integer.MAX_VALUE, Integer.MAX_VALUE);

        assertEquals(65_535, smallest.http2ConnectionWindow());
        assertEquals(65_535, smallest.http2StreamWindow());
        assertEquals(Integer.MAX_VALUE, widest.http2ConnectionWindow());
        assertEquals(Integer.MAX_VALUE, widest.http2StreamWindow());
    }

    @ParameterizedTest
    @ValueSource(ints = {65_534, 0, -1, Integer.MIN_VALUE})
    void aConnectionWindowUnderTheDefaultOfRfc9113IsRefused(int window) {
        var e = assertThrows(IllegalArgumentException.class, () -> withWindows(window, 65_535));

        assertEquals(
                "http2ConnectionWindow must be between 65535 and 2147483647 bytes (RFC 9113 section 6.9.1), got "
                        + window,
                e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {65_534, 0, -1, Integer.MIN_VALUE})
    void aStreamWindowUnderTheDefaultOfRfc9113IsRefused(int window) {
        var e = assertThrows(IllegalArgumentException.class, () -> withWindows(1_048_576, window));

        assertEquals(
                "http2StreamWindow must be between 65535 and 2147483647 bytes (RFC 9113 section 6.9.1), got " + window,
                e.getMessage());
    }

    @Test
    void aStreamWindowWiderThanItsConnectionWindowIsRefused() {
        var e = assertThrows(IllegalArgumentException.class, () -> withWindows(262_144, 262_145));

        assertEquals(
                "http2StreamWindow (262145) must not exceed http2ConnectionWindow (262144): a stream cannot hold more"
                        + " than its connection, so the wider window would never be used",
                e.getMessage());
    }

    @Test
    void aStreamWindowEqualToItsConnectionWindowIsAccepted() {
        assertEquals(262_144, withWindows(262_144, 262_144).http2StreamWindow());
    }
}
