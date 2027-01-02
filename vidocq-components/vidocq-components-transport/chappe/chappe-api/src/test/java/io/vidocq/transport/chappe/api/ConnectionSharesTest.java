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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** {@link ConnectionShares}: the defaults, and the values refused. */
class ConnectionSharesTest {

    @Test
    void theDefaultsAreConservative() {
        var shares = ConnectionShares.DEFAULT;

        assertEquals(2 * ServerConfig.DEFAULT_MAX_CONNECTIONS_PER_ADDRESS, shares.maxPerIpv6Prefix56());
        assertEquals(4 * ServerConfig.DEFAULT_MAX_CONNECTIONS_PER_ADDRESS, shares.maxPerIpv6Prefix48());
        assertEquals(75, shares.shrinkFromPercent());
        assertEquals(10, shares.floorPercent());
        assertSame(shares, ServerConfig.DEFAULT.connectionShares());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -2, Integer.MIN_VALUE})
    void aCeilingIsPositiveOrUnlimited(int ceiling) {
        assertThrows(IllegalArgumentException.class, () -> new ConnectionShares(ceiling, 1, 75, 10));
        assertThrows(IllegalArgumentException.class, () -> new ConnectionShares(1, ceiling, 75, 10));
        assertEquals(-1, new ConnectionShares(-1, -1, 75, 10).maxPerIpv6Prefix56());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 101})
    void aPercentageIsFromOneToAHundred(int percent) {
        assertThrows(IllegalArgumentException.class, () -> new ConnectionShares(1, 1, percent, 10));
        assertThrows(IllegalArgumentException.class, () -> new ConnectionShares(1, 1, 75, percent));
    }

    private static ServerConfig config(ConnectionShares shares) {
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
                d.http2ConnectionWindow(),
                d.http2StreamWindow(),
                shares);
    }

    @Test
    void theConfigurationWithoutTheSharesGetsTheDefault() {
        var d = ServerConfig.DEFAULT;
        var config = new ServerConfig(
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
                d.http2ConnectionWindow(),
                d.http2StreamWindow());

        assertEquals(ConnectionShares.DEFAULT, config.connectionShares());
        assertThrows(NullPointerException.class, () -> config(null));
        assertEquals(
                new ConnectionShares(1, 1, 1, 1),
                config(new ConnectionShares(1, 1, 1, 1)).connectionShares());
    }
}
