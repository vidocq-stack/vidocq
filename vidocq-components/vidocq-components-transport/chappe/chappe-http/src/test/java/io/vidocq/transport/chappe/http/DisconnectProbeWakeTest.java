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
package io.vidocq.transport.chappe.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * BUG-20261226-92: disarming the client-disconnect probe wakes it. It waited out its period, and the connection read
 * no next request meanwhile. The {@code @Timeout}s only stop a hung test; nothing here measures a duration.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class DisconnectProbeWakeTest {

    @Test
    void disarmingAWaitingProbeDoesNotWaitOutItsPeriod() throws Exception {
        var connection = new AtomicReference<HttpConnection>();
        var probe = new CompletableFuture<Thread>();
        try (var server = listening();
                var client = new Socket(
                        InetAddress.getLoopbackAddress(), server.socket().getLocalPort());
                var accepted = server.accept()) {
            var http = new HttpConnection(
                    accepted,
                    request -> {
                        if (request.path().equals("/armed")) {
                            assertTrue(request.onDisconnect(() -> {}));
                            probe.complete(awaitingItsNextRead(connection.get()));
                        }
                        return Response.ok("ok");
                    },
                    ServerConfig.DEFAULT);
            // Hours: only a wake-up ends this wait within the test.
            http.probePeriod(Duration.ofHours(6));
            connection.set(http);
            var serving = Thread.ofVirtual().start(http::run);

            assertTrue(exchange(client, "/armed").startsWith("HTTP/1.1 200"));
            assertTrue(exchange(client, "/next").startsWith("HTTP/1.1 200"), "the next request is read and answered");
            assertTrue(probe.get().join(Duration.ofSeconds(30)), "the disarmed probe ended");

            client.close();
            serving.join();
        }
    }

    @Test
    void anArmedProbeStillSeesTheClientLeaveAfterAWakeUpForNothing() throws Exception {
        var connection = new AtomicReference<HttpConnection>();
        var armed = new CountDownLatch(1);
        var disconnected = new CountDownLatch(1);
        try (var server = listening();
                var client = new Socket(
                        InetAddress.getLoopbackAddress(), server.socket().getLocalPort());
                var accepted = server.accept()) {
            var http = new HttpConnection(
                    accepted,
                    request -> {
                        assertTrue(request.onDisconnect(disconnected::countDown));
                        var probe = awaitingItsNextRead(connection.get());
                        LockSupport.unpark(probe); // park may return for no reason: the probe stays armed
                        armed.countDown();
                        disconnected.await();
                        return Response.ok("gone");
                    },
                    ServerConfig.DEFAULT);
            http.probePeriod(Duration.ofMillis(10));
            connection.set(http);
            var serving = Thread.ofVirtual().start(http::run);

            send(client.getOutputStream(), "/armed");
            armed.await();
            assertFalse(disconnected.await(0, TimeUnit.SECONDS), "no disconnect while the client is there");
            client.close();

            disconnected.await();
            serving.join();
            assertEquals(0, disconnected.getCount());
        }
    }

    private static ServerSocketChannel listening() throws IOException {
        var server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        return server;
    }

    /** The probe of {@code connection}, once it waits between two reads. */
    private static Thread awaitingItsNextRead(HttpConnection connection) {
        var probe = connection.probeThread();
        while (probe.getState() != Thread.State.TIMED_WAITING) {
            Thread.onSpinWait();
        }
        return probe;
    }

    private static void send(OutputStream out, String path) throws IOException {
        out.write(("GET " + path + " HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** Sends a request and reads its whole response, whose body is {@code ok}; what was read on a closed connection. */
    private static String exchange(Socket client, String path) throws IOException {
        send(client.getOutputStream(), path);
        InputStream in = client.getInputStream();
        var response = new StringBuilder();
        while (!response.toString().endsWith("\r\n\r\nok")) {
            int read = in.read();
            if (read < 0) {
                break;
            }
            response.append((char) read);
        }
        return response.toString();
    }
}
