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

import static io.vidocq.transport.chappe.tests.H2TestConnection.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code Server.stop()} ends an HTTP/2 connection gracefully (RFC 9113 §6.8): a {@code GOAWAY(NO_ERROR)} names the last
 * stream it serves, a stream the client opens after it is refused, and the streams in flight complete, within {@code
 * shutdownGracePeriod}, before the connection closes. The connection was closed at once, its streams cut, with no
 * {@code GOAWAY}: a client could not tell which requests it may retry (BUG-20261211-65).
 */
@Timeout(60)
class Http2GracefulStopTest {

    private Server server;

    /** What the handler waits for: released by the test, or by {@link #tearDown()}. */
    private final CountDownLatch hold = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        hold.countDown();
        if (server != null) server.stop();
    }

    @Test
    void stopLetsTheStreamsInFlightCompleteAfterAGoaway() throws Exception {
        var entered = new CountDownLatch(1);
        server = Server.builder()
                .port(0)
                .shutdownGracePeriod(Duration.ofSeconds(20))
                .handler(_ -> {
                    entered.countDown();
                    hold.await();
                    return Response.ok("done");
                })
                .build();
        server.start();

        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();
            assertTrue(entered.await(30, TimeUnit.SECONDS), "the handler must start");

            Thread stopper = Thread.ofVirtual().start(server::stop);

            Frame goaway = h2.poll(10_000);
            assertNotNull(goaway, "a GOAWAY at once");
            assertEquals(TYPE_GOAWAY, goaway.type());
            assertEquals(NO_ERROR, goaway.goawayErrorCode());
            assertEquals(1, ByteBuffer.wrap(goaway.payload()).getInt() & 0x7FFFFFFF, "the last stream served");

            h2.headers(3, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals(REFUSED_STREAM, h2.await(TYPE_RST_STREAM, 3).errorCode(), "a stream after the GOAWAY");
            assertTrue(stopper.isAlive(), "stop() waits for the stream in flight");

            hold.countDown();
            Reply reply = h2.reply(1);
            assertEquals("200", reply.status());
            assertEquals("done", reply.body());
            assertConnectionEnds(h2);
            assertTrue(stopper.join(Duration.ofSeconds(10)), "stop() returns once the stream completed");
        }
    }

    @Test
    void stopSendsAGoawayToAnIdleConnectionAndDoesNotWait() throws Exception {
        server = Server.builder()
                .port(0)
                .shutdownGracePeriod(Duration.ofSeconds(20))
                .handler(_ -> Response.ok("done"))
                .build();
        server.start();

        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals("done", h2.reply(1).body());

            long start = System.nanoTime();
            server.stop();
            long tookMillis = (System.nanoTime() - start) / 1_000_000;

            Frame goaway = h2.poll(10_000);
            assertNotNull(goaway, "a GOAWAY");
            assertEquals(TYPE_GOAWAY, goaway.type());
            assertEquals(NO_ERROR, goaway.goawayErrorCode());
            assertConnectionEnds(h2);
            // A client that keeps its socket open after the GOAWAY does not hold the stop: the connection
            // closes once the GOAWAY is out, no lingering close.
            assertTrue(tookMillis < 1_000, "no stream in flight: stop() took " + tookMillis + " ms");
        }
    }

    /**
     * While the HTTP/2 streams complete, an idle HTTP/1.1 connection is closed, and a request in progress is answered
     * with {@code Connection: close}: neither serves a request that came after {@code stop()}.
     */
    @Test
    void stopServesNoNewHttp11RequestWhileHttp2StreamsComplete() throws Exception {
        var entered = new CountDownLatch(2);
        server = Server.builder()
                .port(0)
                .shutdownGracePeriod(Duration.ofSeconds(20))
                .handler(request -> {
                    if (request.path().equals("/idle")) return Response.ok("idle");
                    entered.countDown();
                    hold.await();
                    return Response.ok("done");
                })
                .build();
        server.start();

        try (var h2 = H2TestConnection.open(server.port());
                var idle = http11(server.port());
                var busy = http11(server.port())) {
            send(idle, "GET /idle HTTP/1.1\r\nHost: a\r\n\r\n");
            assertTrue(readHead(idle.getInputStream()).startsWith("HTTP/1.1 200"));
            assertEquals("idle", new String(idle.getInputStream().readNBytes(4), StandardCharsets.US_ASCII));
            send(busy, "GET /busy HTTP/1.1\r\nHost: a\r\n\r\n");
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();
            assertTrue(entered.await(30, TimeUnit.SECONDS), "both handlers must start");

            Thread stopper = Thread.ofVirtual().start(server::stop);
            assertEquals(TYPE_GOAWAY, h2.poll(10_000).type(), "the HTTP/2 streams are completing");

            assertEquals(-1, idle.getInputStream().read(), "the idle HTTP/1.1 connection is closed");

            hold.countDown();
            String head = readHead(busy.getInputStream()).toLowerCase(java.util.Locale.ROOT);
            assertTrue(head.startsWith("http/1.1 200"), head);
            assertTrue(head.contains("\r\nconnection: close\r\n"), head);
            assertEquals("done", h2.reply(1).body());
            assertTrue(stopper.join(Duration.ofSeconds(10)), "stop() returns once the streams completed");
        }
    }

    /**
     * With no HTTP/2 connection to wait for, {@code stop()} still lets the HTTP/1.1 request in progress finish, within
     * {@code shutdownGracePeriod}: its response is written, with {@code Connection: close}, before the socket closes.
     */
    @Test
    void stopLetsTheHttp11RequestInProgressCompleteAfterTheHttp2StreamsDid() throws Exception {
        var entered = new CountDownLatch(1);
        server = Server.builder()
                .port(0)
                .shutdownGracePeriod(Duration.ofSeconds(20))
                .handler(_ -> {
                    entered.countDown();
                    hold.await();
                    return Response.ok("done");
                })
                .build();
        server.start();

        try (var busy = http11(server.port())) {
            send(busy, "GET /busy HTTP/1.1\r\nHost: a\r\n\r\n");
            assertTrue(entered.await(30, TimeUnit.SECONDS), "the handler must start");

            Thread stopper = Thread.ofVirtual().start(server::stop);
            assertFalse(stopper.join(Duration.ofMillis(500)), "stop() waits for the request in progress");

            hold.countDown();
            String head = readHead(busy.getInputStream()).toLowerCase(java.util.Locale.ROOT);
            assertTrue(head.startsWith("http/1.1 200"), head);
            assertTrue(head.contains("\r\nconnection: close\r\n"), head);
            assertTrue(stopper.join(Duration.ofSeconds(10)), "stop() returns once the response is out");
        }
    }

    private static Socket http11(int port) throws IOException {
        var socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setSoTimeout(10_000);
        return socket;
    }

    private static void send(Socket socket, String request) throws IOException {
        socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
    }

    /** The response head, up to the empty line. */
    private static String readHead(InputStream in) throws IOException {
        var head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int b = in.read();
            if (b < 0) throw new IOException("connection ended in the head: " + head);
            head.append((char) b);
        }
        return head.toString();
    }

    /** The connection ends after the frames read so far: no second GOAWAY, no other frame. */
    private static void assertConnectionEnds(H2TestConnection h2) {
        assertThrows(IOException.class, () -> {
            Frame next = h2.poll(5_000);
            throw new AssertionError(next == null ? "the connection stays open" : "one more frame: " + next.type());
        });
    }
}
