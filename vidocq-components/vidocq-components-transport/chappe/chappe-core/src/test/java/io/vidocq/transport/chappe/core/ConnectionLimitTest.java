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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntSupplier;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.ServerConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A server handles at most {@code maxConnections} connections at once (BUG-20261210-81): the next client waits in the
 * backlog until one ends, then is served, and each connection leaves the count when it ends.
 */
@Timeout(60)
class ConnectionLimitTest {

    private static final byte[] GET = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    @Test
    void aClientPastTheLimitIsServedOnceAConnectionEnds() throws Exception {
        var server = (ChappeServer) new ChappeServerBuilder()
                .host("127.0.0.1")
                .port(0)
                .maxConnections(2)
                .handler(_ -> Response.ok("served"))
                .build();
        server.start();
        try (var first = new Socket(InetAddress.getLoopbackAddress(), server.port());
                var second = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            awaitCount(server::connectionsInUse, 2);
            try (var third = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                third.getOutputStream().write(GET);
                third.setSoTimeout(500);
                // Never accepted while the two others are open, so never answered: the bound only ends the read.
                assertThrows(SocketTimeoutException.class, () -> third.getInputStream()
                        .read());
                assertEquals(2, server.connectionsInUse());

                first.close();
                third.setSoTimeout(10_000);
                assertTrue(readStatusLine(third.getInputStream()).startsWith("HTTP/1.1 200"));
                assertEquals(2, server.connectionsInUse(), "the second and the third");
            }
            second.close();
            awaitCount(server::connectionsInUse, 0);
        } finally {
            server.stop();
        }
    }

    @Test
    void aConnectionWhoseTlsHandshakeFailsLeavesTheCount() throws Exception {
        var server = (ChappeServer) new ChappeServerBuilder()
                .host("127.0.0.1")
                .port(0)
                .maxConnections(1)
                .tls(javax.net.ssl.SSLContext.getDefault())
                .handler(_ -> Response.ok("unused"))
                .build();
        server.start();
        try {
            for (int i = 0; i < 3; i++) {
                try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                    socket.getOutputStream().write(GET); // not a TLS record: the handshake fails
                    socket.setSoTimeout(10_000);
                    drain(socket.getInputStream());
                }
                awaitCount(server::connectionsInUse, 0);
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void theBuilderDefaultsToTenThousandAndTakesMinusOneForNoLimit() {
        Server byDefault = new ChappeServerBuilder().handler(_ -> Response.ok()).build();
        Server unlimited = new ChappeServerBuilder()
                .maxConnections(ServerConfig.UNLIMITED_CONNECTIONS)
                .streamIdleTimeout(Duration.ofSeconds(3))
                .handler(_ -> Response.ok())
                .build();

        assertEquals(10_000, byDefault.config().maxConnections());
        assertEquals(Duration.ofMinutes(5), byDefault.config().streamIdleTimeout());
        assertEquals(-1, unlimited.config().maxConnections());
        assertEquals(Duration.ofSeconds(3), unlimited.config().streamIdleTimeout());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -2})
    void theBuilderRefusesZeroAndBelowMinusOne(int max) {
        var builder = new ChappeServerBuilder();

        assertThrows(IllegalArgumentException.class, () -> builder.maxConnections(max));
    }

    @Test
    void aBuilderOfAnotherProviderDoesNotSupportTheNewSettings() {
        Server.Builder older = new ForeignBuilder();

        assertThrows(UnsupportedOperationException.class, () -> older.maxConnections(1));
        assertThrows(UnsupportedOperationException.class, () -> older.streamIdleTimeout(Duration.ZERO));
        assertThrows(UnsupportedOperationException.class, () -> older.maxConnectionsPerAddress(1));
    }

    @Test
    void anUnlimitedServerStillCountsItsConnections() {
        var slots = new ConnectionSlots(ServerConfig.UNLIMITED_CONNECTIONS);
        for (int i = 0; i < 20_000; i++) {
            assertTrue(slots.free());
            slots.tryTake(null);
        }
        assertEquals(20_000, slots.taken());
        slots.giveBack(null);
        assertEquals(19_999, slots.taken());
    }

    private static String readStatusLine(InputStream in) throws IOException {
        var line = new StringBuilder();
        int b;
        while ((b = in.read()) != -1 && b != '\r') line.append((char) b);
        return line.toString();
    }

    private static void drain(InputStream in) {
        try {
            while (in.read() != -1) {
                // the server ends the connection
            }
        } catch (IOException _) {
            // a reset ends it too
        }
    }

    /** Waits up to 10 s for {@code count} to read {@code expected}. */
    private static void awaitCount(IntSupplier count, int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (count.getAsInt() != expected) {
            assertTrue(
                    System.nanoTime() < deadline, "connections in use: " + count.getAsInt() + ", expected " + expected);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
    }

    /** A builder of another provider, written before the new settings. */
    private static final class ForeignBuilder implements Server.Builder {
        @Override
        public Server.Builder port(int port) {
            return this;
        }

        @Override
        public Server.Builder host(String host) {
            return this;
        }

        @Override
        public Server.Builder handler(io.vidocq.transport.chappe.api.Handler handler) {
            return this;
        }

        @Override
        public Server.Builder backlog(int backlog) {
            return this;
        }

        @Override
        public Server.Builder readTimeout(Duration timeout) {
            return this;
        }

        @Override
        public Server.Builder writeTimeout(Duration timeout) {
            return this;
        }

        @Override
        public Server.Builder idleTimeout(Duration timeout) {
            return this;
        }

        @Override
        public Server.Builder maxRequestSize(long bytes) {
            return this;
        }

        @Override
        public Server.Builder maxHeaderSize(int bytes) {
            return this;
        }

        @Override
        public Server.Builder maxDrainSize(long bytes) {
            return this;
        }

        @Override
        public Server.Builder tls(
                javax.net.ssl.SSLContext sslContext, io.vidocq.transport.chappe.api.ClientAuth clientAuth) {
            return this;
        }

        @Override
        public Server.Builder alpnProtocols(String... protocols) {
            return this;
        }

        @Override
        public Server.Builder shutdownGracePeriod(Duration duration) {
            return this;
        }

        @Override
        public Server.Builder exposeBuildInfo(boolean expose) {
            return this;
        }

        @Override
        public Server build() {
            throw new UnsupportedOperationException();
        }
    }
}
