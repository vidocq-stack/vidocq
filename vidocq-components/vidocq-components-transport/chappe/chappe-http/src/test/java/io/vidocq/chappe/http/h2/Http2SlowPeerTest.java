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
package io.vidocq.chappe.http.h2;

import static io.vidocq.chappe.http.h2.H2Peer.CANCEL;
import static io.vidocq.chappe.http.h2.H2Peer.SETTINGS_INITIAL_WINDOW_SIZE;
import static io.vidocq.chappe.http.h2.H2Peer.data;
import static io.vidocq.chappe.http.h2.H2Peer.endOf;
import static io.vidocq.chappe.http.h2.H2Peer.reset;
import static io.vidocq.chappe.http.h2.H2Peer.status;
import static io.vidocq.chappe.http.h2.H2Peer.windowUpdate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.chappe.api.Body;
import io.vidocq.chappe.api.ClientAuth;
import io.vidocq.chappe.api.GrpcCall;
import io.vidocq.chappe.api.GrpcDispatch;
import io.vidocq.chappe.api.GrpcHandler;
import io.vidocq.chappe.api.Handler;
import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.ServerConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A served HTTP/2 stream must not let its peer hold it, and its handler's thread, for as long as the peer likes by
 * trickling its frames: a reader that opens its stream window a byte at a time is cut once its stream has waited {@code
 * writeTimeout} without sending 1 KiB, one that opens the connection window a byte at a time ends the connection once
 * it was credited less than 1 KiB in {@code writeTimeout} (BUG-20261210-82), and an upload of a byte at a time once its
 * reader has waited
 * {@code readTimeout} without receiving 1 KiB (BUG-20261210-83), and a gRPC call, which no {@code readTimeout} bounds,
 * once its stream moved no DATA either way for {@code streamIdleTimeout} (BUG-20261210-84). A client that reads or
 * sends steadily is served, and so is a gRPC call that sends while its client is silent. The
 * client paces its frames on a scheduler; the bounds of the trickling tests only make a fixed server fail sooner, and
 * the steady clients run well inside theirs.
 */
@Timeout(60)
class Http2SlowPeerTest {

    private static final int ENHANCE_YOUR_CALM = 0xb;
    private static final Duration TIGHT = Duration.ofMillis(400);
    private static final Duration ROOMY = Duration.ofSeconds(3);
    private static final Duration WAIT = Duration.ofSeconds(15);

    private final ScheduledExecutorService client =
            Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());

    @AfterEach
    void stopTheClient() {
        client.shutdownNow();
    }

    /** {@code DEFAULT} with these read and write timeouts. */
    static ServerConfig config(Duration readTimeout, Duration writeTimeout) {
        var d = ServerConfig.DEFAULT;
        return new ServerConfig(
                d.host(),
                d.port(),
                d.backlog(),
                readTimeout,
                writeTimeout,
                d.idleTimeout(),
                d.maxRequestSize(),
                d.maxHeaderSize(),
                d.maxDrainSize(),
                null,
                ClientAuth.NONE,
                d.alpnProtocols(),
                d.shutdownGracePeriod(),
                false);
    }

    /** Sends {@code frame} every {@code periodMillis}, until the test ends or the connection does. */
    private void every(long periodMillis, H2Peer peer, byte[] frame) {
        // cancelled with the scheduler, when the test ends
        var _ = client.scheduleWithFixedDelay(() -> sendQuietly(peer, frame), 0, periodMillis, TimeUnit.MILLISECONDS);
    }

    private static void sendQuietly(H2Peer peer, byte[] frame) {
        try {
            peer.send(frame);
        } catch (IOException _) {
            // the connection ended: nothing more to send
        }
    }

    private static Handler bodyOf(int length) {
        return _ -> Response.ok(Body.of(new byte[length]));
    }

    @Test
    void aReaderThatOpensItsStreamWindowAByteAtATimeIsCut() throws Exception {
        try (var peer = new H2Peer(bodyOf(200_000), config(ROOMY, TIGHT))) {
            peer.send(windowUpdate(0, 10 << 20));
            peer.send(H2Wire.headers(1, true, H2Wire.get()));
            every(50, peer, windowUpdate(1, 1));

            var reset = peer.await(reset(1), WAIT);

            assertNotNull(reset, "the stream should be reset: its window grows a byte at a time");
            assertEquals(CANCEL, reset.errorCode());
            assertTrue(peer.dataBytes(1) < 65_535 + 1_024, "DATA bytes sent: " + peer.dataBytes(1));
        }
    }

    @Test
    void aReaderThatOpensTheConnectionWindowAByteAtATimeIsCut() throws Exception {
        try (var peer = new H2Peer(bodyOf(200_000), config(ROOMY, TIGHT), SETTINGS_INITIAL_WINDOW_SIZE, 1 << 20)) {
            peer.send(H2Wire.headers(1, true, H2Wire.get()));
            every(50, peer, windowUpdate(0, 1));

            var goaway = peer.await(f -> f.type() == H2Peer.TYPE_GOAWAY, WAIT);

            assertNotNull(goaway, "the connection should end: its window grows a byte at a time");
            assertEquals(ENHANCE_YOUR_CALM, goaway.errorCode());
        }
    }

    @Test
    void aReaderThatKeepsReadingIsServedToTheEnd() throws Exception {
        try (var peer = new H2Peer(bodyOf(32_768), config(ROOMY, ROOMY), SETTINGS_INITIAL_WINDOW_SIZE, 1_024)) {
            peer.send(windowUpdate(0, 10 << 20));
            peer.send(H2Wire.headers(1, true, H2Wire.get()));
            every(20, peer, windowUpdate(1, 1_024));

            assertNotNull(peer.await(endOf(1), WAIT), "the response should end");
            assertEquals(32_768, peer.dataBytes(1));
        }
    }

    @Test
    void aBodySentAByteAtATimeIsCut() throws Exception {
        var read = new AtomicInteger(-1);
        Handler readAll = request -> {
            read.set(request.body().asInputStream().readAllBytes().length);
            return Response.ok("read");
        };
        try (var peer = new H2Peer(readAll, config(TIGHT, ROOMY))) {
            peer.send(H2Wire.headers(1, false, H2Wire.request("POST", "http", "localhost")));
            every(50, peer, data(1, 1, false));

            assertNotNull(peer.await(status(1, "400"), WAIT), "the body read should fail: a byte at a time");
            assertEquals(-1, read.get(), "the handler never had the whole body");
        }
    }

    @Test
    void aBodySentSteadilyIsReadToTheEnd() throws Exception {
        var read = new AtomicInteger(-1);
        Handler readAll = request -> {
            read.set(request.body().asInputStream().readAllBytes().length);
            return Response.ok("read");
        };
        try (var peer = new H2Peer(readAll, config(ROOMY, ROOMY))) {
            peer.send(H2Wire.headers(1, false, H2Wire.request("POST", "http", "localhost")));
            var sent = new AtomicInteger();
            var _ = client.scheduleWithFixedDelay(
                    () -> {
                        int n = sent.incrementAndGet();
                        if (n <= 20) sendQuietly(peer, data(1, 1_024, n == 20));
                    },
                    0,
                    20,
                    TimeUnit.MILLISECONDS);

            assertNotNull(peer.await(status(1, "200"), WAIT), "the steady body should be read");
            assertEquals(20 * 1_024, read.get());
        }
    }

    /** {@code DEFAULT} with this stream idle timeout. */
    static ServerConfig idle(Duration streamIdleTimeout) {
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
                streamIdleTimeout);
    }

    private static byte[] grpcCall() {
        return H2Wire.headers(
                1, false, H2Wire.request("POST", "http", "localhost", "content-type", "application/grpc"));
    }

    @Test
    void aGrpcCallIdleBothWaysIsCut() throws Exception {
        var failure = new AtomicReference<Throwable>();
        GrpcHandler receiveOne = call -> {
            try {
                call.receive();
            } catch (IOException e) {
                failure.set(e);
                throw e;
            }
        };
        try (var peer = new H2Peer(_ -> new GrpcDispatch(receiveOne), idle(TIGHT))) {
            peer.send(grpcCall());

            assertNotNull(peer.await(endOf(1).or(reset(1)), WAIT), "the idle call should end");
            assertInstanceOf(SocketTimeoutException.class, failure.get());
        }
    }

    @Test
    void aGrpcCallThatSendsWhileItsClientIsSilentIsNotCut() throws Exception {
        var sendsDone = new CountDownLatch(1);
        var receiveFailed = new AtomicReference<String>("never");
        GrpcHandler sendWhileReceiving = call -> {
            var sent = new AtomicInteger();
            var _ = client.scheduleWithFixedDelay(
                    () -> {
                        if (sent.incrementAndGet() > 100) {
                            sendsDone.countDown();
                        } else {
                            sendMessage(call);
                        }
                    },
                    0,
                    20,
                    TimeUnit.MILLISECONDS);
            try {
                call.receive();
            } catch (IOException _) {
                receiveFailed.set(sendsDone.getCount() == 0 ? "after the sends" : "during the sends");
            }
        };
        try (var peer = new H2Peer(_ -> new GrpcDispatch(sendWhileReceiving), idle(ROOMY))) {
            peer.send(windowUpdate(0, 10 << 20));
            peer.send(grpcCall());
            // 100 messages of 10 bytes, in 2 s or so: within the idle timeout of 3 s only as long as they keep going.
            assertTrue(sendsDone.await(30, TimeUnit.SECONDS), "the handler's sends should end");
            assertNotNull(peer.await(endOf(1).or(reset(1)), WAIT), "the call should end once idle");

            assertEquals("after the sends", receiveFailed.get(), "the receive should outlast the sends");
        }
    }

    private static void sendMessage(GrpcCall call) {
        try {
            call.send(new byte[10]);
        } catch (IOException _) {
            // the call ended
        }
    }
}
