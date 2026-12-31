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
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code maxConnections} (BUG-20261210-81) and {@code streamIdleTimeout} (BUG-20261210-84): their defaults, the
 * constructors of the previous releases that give them, and the values refused.
 */
class ServerConfigLimitsTest {

    private static ServerConfig withMaxConnections(int maxConnections) {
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
                maxConnections,
                Duration.ofSeconds(7));
    }

    @Test
    void theDefaultsBoundConnectionsAndIdleStreams() {
        assertEquals(10_000, ServerConfig.DEFAULT.maxConnections());
        assertEquals(Duration.ofMinutes(5), ServerConfig.DEFAULT.streamIdleTimeout());
    }

    @Test
    void theConstructorsOfThePreviousReleasesGiveTheDefaults() {
        var d = ServerConfig.DEFAULT;
        var withBuildInfo = new ServerConfig(
                "localhost",
                1,
                2,
                d.readTimeout(),
                d.writeTimeout(),
                d.idleTimeout(),
                3,
                4,
                5,
                null,
                ClientAuth.NONE,
                List.of("h2"),
                d.shutdownGracePeriod(),
                true);
        var withoutBuildInfo = new ServerConfig(
                "localhost",
                1,
                2,
                d.readTimeout(),
                d.writeTimeout(),
                d.idleTimeout(),
                3,
                4,
                5,
                null,
                ClientAuth.NONE,
                List.of("h2"),
                d.shutdownGracePeriod());

        for (var config : List.of(withBuildInfo, withoutBuildInfo)) {
            assertEquals(ServerConfig.DEFAULT_MAX_CONNECTIONS, config.maxConnections());
            assertEquals(ServerConfig.DEFAULT_STREAM_IDLE_TIMEOUT, config.streamIdleTimeout());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1, 10_000, Integer.MAX_VALUE})
    void aPositiveLimitOrMinusOneIsAccepted(int maxConnections) {
        var config = withMaxConnections(maxConnections);

        assertEquals(maxConnections, config.maxConnections());
        assertEquals(Duration.ofSeconds(7), config.streamIdleTimeout());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -2, Integer.MIN_VALUE})
    void zeroAndBelowMinusOneAreRefused(int maxConnections) {
        var e = assertThrows(IllegalArgumentException.class, () -> withMaxConnections(maxConnections));

        assertEquals("maxConnections must be positive, or -1 for no limit, got " + maxConnections, e.getMessage());
    }
}
