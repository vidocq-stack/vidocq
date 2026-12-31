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
package io.vidocq.transport.chappe.http.h2;

import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.CANCEL;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.SETTINGS_INITIAL_WINDOW_SIZE;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.data;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.endOf;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.reset;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.status;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.windowUpdate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.testsupport.h2.H2Peer;
import io.vidocq.transport.chappe.testsupport.h2.H2Wire;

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
}
