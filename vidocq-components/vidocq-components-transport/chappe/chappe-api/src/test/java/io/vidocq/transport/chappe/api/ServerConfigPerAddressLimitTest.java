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
 * {@code maxConnectionsPerAddress} (BUG-20261216-21): its default, the constructor of the previous release that gives
 * it, and the values refused.
 */
class ServerConfigPerAddressLimitTest {

    private static ServerConfig withPerAddress(int maxConnectionsPerAddress) {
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
                20,
                Duration.ofSeconds(7),
                maxConnectionsPerAddress);
    }

    @Test
    void theDefaultIsATenthOfTheConnectionLimit() {
        assertEquals(1_000, ServerConfig.DEFAULT_MAX_CONNECTIONS_PER_ADDRESS);
        assertEquals(1_000, ServerConfig.DEFAULT.maxConnectionsPerAddress());
    }

    @Test
    void theConstructorOfThePreviousReleaseGivesTheDefault() {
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
                Duration.ofSeconds(7));

        assertEquals(20, previous.maxConnections());
        assertEquals(ServerConfig.DEFAULT_MAX_CONNECTIONS_PER_ADDRESS, previous.maxConnectionsPerAddress());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1, 1_000, Integer.MAX_VALUE})
    void aPositiveLimitOrMinusOneIsAccepted(int max) {
        assertEquals(max, withPerAddress(max).maxConnectionsPerAddress());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -2, Integer.MIN_VALUE})
    void zeroAndBelowMinusOneAreRefused(int max) {
        var e = assertThrows(IllegalArgumentException.class, () -> withPerAddress(max));

        assertEquals("maxConnectionsPerAddress must be positive, or -1 for no limit, got " + max, e.getMessage());
    }
}
