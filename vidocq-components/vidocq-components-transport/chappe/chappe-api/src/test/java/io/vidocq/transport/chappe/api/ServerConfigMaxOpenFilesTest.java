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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** {@link ServerConfig#maxOpenFiles()}: its default, its bounds, and the constructor of the previous release. */
class ServerConfigMaxOpenFilesTest {

    private static ServerConfig withMaxOpenFiles(int maxOpenFiles) {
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
                d.connectionShares(),
                maxOpenFiles);
    }

    @Test
    void theDefaultIsTwoHundredAndFiftySixFiles() {
        assertEquals(256, ServerConfig.DEFAULT_MAX_OPEN_FILES);
        assertEquals(256, ServerConfig.DEFAULT.maxOpenFiles());
    }

    @Test
    void aPositiveNumberAndNoLimitAreAccepted() {
        assertEquals(1, withMaxOpenFiles(1).maxOpenFiles());
        assertEquals(ServerConfig.UNLIMITED_CONNECTIONS, withMaxOpenFiles(-1).maxOpenFiles());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -2, Integer.MIN_VALUE})
    void zeroAndWhatIsBelowNoLimitAreRefused(int max) {
        var e = assertThrows(IllegalArgumentException.class, () -> withMaxOpenFiles(max));

        assertEquals("maxOpenFiles must be positive, or -1 for no limit, got " + max, e.getMessage());
    }

    @Test
    void theConstructorWithConnectionSharesGetsTheDefault() {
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
                d.maxConnections(),
                d.streamIdleTimeout(),
                d.maxConnectionsPerAddress(),
                d.http2ConnectionWindow(),
                d.http2StreamWindow(),
                d.connectionShares());

        assertEquals(ServerConfig.DEFAULT_MAX_OPEN_FILES, previous.maxOpenFiles());
        assertEquals(d.connectionShares(), previous.connectionShares());
    }

    @Test
    void theConstructorOfThePreviousReleaseGetsTheDefault() {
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
                d.maxConnections(),
                d.streamIdleTimeout(),
                d.maxConnectionsPerAddress(),
                d.http2ConnectionWindow(),
                d.http2StreamWindow());

        assertEquals(ServerConfig.DEFAULT_MAX_OPEN_FILES, previous.maxOpenFiles());
    }
}
