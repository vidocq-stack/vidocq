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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;

import io.vidocq.transport.chappe.api.ConnectionShares;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.Test;

/** The shares of the connections reach the server from its builder. */
class ChappeServerBuilderSharesTest {

    @Test
    void theBuilderTakesTheSharesAndRefusesNull() {
        Server.Builder builder = new ChappeServerBuilder();

        assertThrows(NullPointerException.class, () -> builder.connectionShares(null));
        assertSame(builder, builder.connectionShares(new ConnectionShares(10, 10, 100, 10)));
    }

    @Test
    void aServerBuiltWithSharesAcceptsItsFirstConnection() throws IOException {
        Server server = new ChappeServerBuilder()
                .port(0)
                .connectionShares(new ConnectionShares(1, 1, 100, 10))
                .handler(_ -> Response.ok("served"))
                .build();
        server.start();
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            assertTrue(socket.isConnected());
        } finally {
            server.stop();
        }
    }
}
