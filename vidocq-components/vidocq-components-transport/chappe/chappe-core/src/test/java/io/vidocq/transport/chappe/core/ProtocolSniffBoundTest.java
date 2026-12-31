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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The bytes that tell HTTP/2 from HTTP/1.1 on a cleartext connection must arrive within one {@code idleTimeout} in all
 * (BUG-20261210-85): each of the six reads of the sniff used to get a whole {@code idleTimeout}, so a client sending
 * {@code PRI * } a byte at a time held the connection for up to six of them.
 */
@Timeout(30)
class ProtocolSniffBoundTest {

    /** The pace of the client, under {@link #IDLE}: each byte came within the bound of the read that waited for it. */
    private static final long PACE_MILLIS = 300;

    private static final Duration IDLE = Duration.ofMillis(400);

    @Test
    void theSniffEndsOneIdleTimeoutAfterItStartedWhateverTheClientSends() throws Exception {
        var d = ServerConfig.DEFAULT;
        var config = new ServerConfig(
                "127.0.0.1",
                0,
                d.backlog(),
                d.readTimeout(),
                d.writeTimeout(),
                IDLE,
                d.maxRequestSize(),
                d.maxHeaderSize(),
                d.maxDrainSize(),
                null,
                ClientAuth.NONE,
                d.alpnProtocols(),
                d.shutdownGracePeriod(),
                false);
        var server = new ChappeServer(config, _ -> Response.ok("unused"));
        server.start();
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            var closed = new CountDownLatch(1);
            Thread.ofVirtual().start(() -> awaitEnd(socket, closed));
            byte[] probe = "PRI * ".getBytes(StandardCharsets.US_ASCII);
            int sent = 0;
            var out = socket.getOutputStream();
            boolean open = true;
            for (int i = 0; i < probe.length && open; i++) {
                open = !closed.await(PACE_MILLIS, TimeUnit.MILLISECONDS) && write(out, probe[i]);
                if (open) sent++;
            }

            assertTrue(closed.await(10, TimeUnit.SECONDS), "the server should close the connection");
            assertTrue(sent < probe.length, "the server waited for all " + sent + " bytes of the sniff");
        } finally {
            server.stop();
        }
    }

    @Test
    void eachReadOfTheSniffGetsWhatIsLeftOfOneIdleTimeout() {
        assertEquals(Duration.ofMillis(300), ChappeServer.sniffTimeLeft(IDLE, TimeUnit.MILLISECONDS.toNanos(100)));
        assertEquals(Duration.ZERO, ChappeServer.sniffTimeLeft(IDLE, TimeUnit.MILLISECONDS.toNanos(400)));
        assertEquals(Duration.ZERO, ChappeServer.sniffTimeLeft(IDLE, TimeUnit.SECONDS.toNanos(5)));
        assertEquals(Duration.ZERO, ChappeServer.sniffTimeLeft(Duration.ZERO, 0));
        assertEquals(Duration.ZERO, ChappeServer.sniffTimeLeft(Duration.ofSeconds(-1), 0));
        assertEquals(Duration.ZERO, ChappeServer.sniffTimeLeft(null, 0));
        var years = Duration.ofDays(365L * 1_000);
        assertEquals(years.minusNanos(1), ChappeServer.sniffTimeLeft(years, 1));
    }

    private static boolean write(java.io.OutputStream out, byte b) {
        try {
            out.write(b);
            out.flush();
            return true;
        } catch (IOException _) {
            return false;
        }
    }

    /** Reads until the server ends the connection, then opens {@code closed}. */
    private static void awaitEnd(Socket socket, CountDownLatch closed) {
        try (InputStream in = socket.getInputStream()) {
            int b = 0;
            while (b != -1) b = in.read();
        } catch (IOException _) {
            // a reset ends it too
        } finally {
            closed.countDown();
        }
    }
}
