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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.security.NoSuchAlgorithmException;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A connection whose setup fails after {@code accept()}, before any protocol runs, is closed: the client sees the end of
 * the stream at once. It used to be left open, one descriptor per connection, with the client waiting for good
 * (BUG-20261206-111).
 */
@Timeout(60)
class ConnectionSetupFailureTest {

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void aTlsConnectionWhoseEngineCannotBeCreatedIsClosed() throws IOException, NoSuchAlgorithmException {
        // Never initialised: createSSLEngine() throws IllegalStateException on the connection's thread.
        var unusable = SSLContext.getInstance("TLS");
        server = Server.builder()
                .host("127.0.0.1")
                .port(0)
                .tls(unusable)
                .handler(_ -> Response.ok("unreachable"))
                .build();
        server.start();

        try (var socket = new Socket()) {
            // The address the listener is bound to: no host name to resolve.
            socket.connect(server.localAddress(), 10_000);
            // Before the fix the server neither wrote nor closed: this read ended in a SocketTimeoutException.
            socket.setSoTimeout(10_000);
            assertEquals(-1, readOrReset(socket), "the server must close the connection whose setup failed");
        }
    }

    /** The next byte, or -1 at the end of the stream or on a reset: both mean the server closed. */
    private static int readOrReset(Socket socket) throws IOException {
        try {
            return socket.getInputStream().read();
        } catch (SocketException _) {
            return -1;
        }
    }
}
