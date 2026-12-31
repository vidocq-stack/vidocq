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
package io.vidocq.transport.chappe.grpc.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.http.internal.SetupWatchdog;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The setup of a connection, connect, TLS handshake and HTTP/2 preface, is bounded as a whole by the connect timeout,
 * and no other call nor {@code close()} waits behind it (BUG-20261210-5). The server here trickles its SETTINGS frame
 * a byte at a time: each read gets a byte well within the timeout, the frame takes minutes.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class GrpcClientSetupTest {

    private static final byte[] PING = {1};

    @Test
    void aServerThatTricklesItsPrefaceIsCutAtTheConnectTimeout() throws Exception {
        try (var server = new TricklingServer();
                var client = GrpcClient.builder(server.uri())
                        .connectTimeout(Duration.ofMillis(500))
                        .deadline(Duration.ofMinutes(5))
                        .build()) {
            GrpcResponse response = client.unary("s.S", "M", PING);

            assertEquals(GrpcStatus.UNAVAILABLE, response.status(), response.toString());
            assertTrue(response.statusMessage().contains("connection setup"), response.statusMessage());
        }
    }

    @Test
    void aCallDoesNotWaitPastItsDeadlineForAnotherCallsConnection() throws Exception {
        try (var server = new TricklingServer()) {
            var client = GrpcClient.builder(server.uri())
                    .connectTimeout(Duration.ofMinutes(5))
                    .build();
            var opening = CompletableFuture.supplyAsync(() -> call(client, Duration.ofMinutes(5)), runner());
            assertTrue(server.accepted.await(10, TimeUnit.SECONDS), "the first call connects");

            GrpcResponse second = call(client, Duration.ofMillis(300));

            assertEquals(GrpcStatus.DEADLINE_EXCEEDED, second.status(), second.toString());
            client.close();
            assertThrows(IllegalStateException.class, () -> client.unary("s.S", "M", PING));
            server.dropClients();
            GrpcResponse first = opening.get(10, TimeUnit.SECONDS);
            assertNotEquals(GrpcStatus.OK, first.status(), first.toString());
        }
    }

    /**
     * A resolver that does not answer holds the caller up to the connect timeout only: the system resolver has no
     * timeout of the caller's, and closing the socket does not end it (BUG-20261210-77).
     */
    @Test
    void aResolutionThatDoesNotEndIsCutAtTheConnectTimeout() {
        var release = new CountDownLatch(1);
        SetupWatchdog.Resolver stuck = _ -> {
            try {
                release.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            throw new UnknownHostException("released");
        };
        try {
            long start = System.nanoTime();
            var timeout = assertThrows(
                    SocketTimeoutException.class,
                    () -> ClientConnection.open(URI.create("http://slow.invalid:50051"), null, 300, stuck));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertTrue(timeout.getMessage().contains("slow.invalid"), timeout.getMessage());
            assertTrue(elapsed < 10_000, "returned after " + elapsed + " ms");
        } finally {
            release.countDown();
        }
    }

    /** What the resolver throws reaches the caller as it is. */
    @Test
    void anUnknownHostFailsTheSetupWithTheResolversException() {
        SetupWatchdog.Resolver unknown = host -> {
            throw new UnknownHostException(host);
        };
        SetupWatchdog.Resolver broken = _ -> {
            throw new IllegalStateException("broken resolver");
        };
        var target = URI.create("http://nowhere.invalid:50051");

        var failure =
                assertThrows(UnknownHostException.class, () -> ClientConnection.open(target, null, 5_000, unknown));
        assertEquals("nowhere.invalid", failure.getMessage());
        assertThrows(IllegalStateException.class, () -> ClientConnection.open(target, null, 5_000, broken));
    }

    /**
     * An {@link Error} of the resolver reaches the caller at once, as the cause of an {@code IOException}: it used
     * to end the resolving thread without completing the lookup, and the caller got a {@code
     * SocketTimeoutException} at the deadline, which hid it.
     */
    @Test
    void anErrorOfTheResolverReachesTheCallerAtOnce() {
        var thrown = new NoClassDefFoundError("a resolver that does not link");
        SetupWatchdog.Resolver failing = _ -> {
            throw thrown;
        };
        var target = URI.create("http://nowhere.invalid:50051");

        long start = System.nanoTime();
        var failure = assertThrows(IOException.class, () -> ClientConnection.open(target, null, 60_000, failing));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertEquals(IOException.class, failure.getClass(), "not a timeout: " + failure);
        assertSame(thrown, failure.getCause());
        assertTrue(elapsedMillis < 30_000, "failed after " + elapsedMillis + " ms, the deadline was 60 s");
    }

    private static GrpcResponse call(GrpcClient client, Duration deadline) {
        try {
            return client.unary(GrpcRequest.builder("s.S", "M")
                    .message(PING)
                    .deadline(deadline)
                    .build());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static java.util.concurrent.Executor runner() {
        return command -> Thread.ofVirtual().start(command);
    }

    /**
     * Accepts connections and writes, on each, a SETTINGS frame header announcing 2400 bytes, then one byte of it
     * every 50 ms, until it is closed.
     */
    private static final class TricklingServer implements AutoCloseable {

        final CountDownLatch accepted = new CountDownLatch(1);
        private final ServerSocket socket;
        private final java.util.List<Socket> clients = new java.util.concurrent.CopyOnWriteArrayList<>();

        TricklingServer() throws IOException {
            socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(this::acceptLoop);
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + socket.getLocalPort());
        }

        private void acceptLoop() {
            try {
                while (!socket.isClosed()) {
                    Socket client = socket.accept();
                    clients.add(client);
                    accepted.countDown();
                    Thread.ofVirtual().start(() -> trickle(client));
                }
            } catch (IOException _) {
                // closed: the test is over
            }
        }

        private static void trickle(Socket client) {
            try {
                OutputStream out = client.getOutputStream();
                int length = 2400;
                out.write(new byte[] {(byte) (length >>> 16), (byte) (length >>> 8), (byte) length, 4, 0, 0, 0, 0, 0});
                out.flush();
                for (int i = 0; i < length && !client.isClosed(); i++) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
                    out.write(0);
                    out.flush();
                }
            } catch (IOException _) {
                // the client gave up
            }
        }

        void dropClients() {
            for (Socket client : clients) {
                try {
                    client.close();
                } catch (IOException _) {
                    // already closed
                }
            }
        }

        @Override
        public void close() throws IOException {
            dropClients();
            socket.close();
        }
    }
}
