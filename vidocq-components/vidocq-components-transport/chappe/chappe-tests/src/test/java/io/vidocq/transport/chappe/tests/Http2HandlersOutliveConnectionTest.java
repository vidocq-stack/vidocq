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
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The handlers of a connection the peer closed run on (BUG-20261204-02): nothing interrupts
 * application code, and its streams are cancelled. They count against the peer that left them, by
 * its address: up to SETTINGS_MAX_CONCURRENT_STREAMS of them are free, and past that each one takes
 * a place from every connection of that peer. Before the fix, each new connection started from zero,
 * so a peer that kept closing its connection ran as many handlers as it liked.
 *
 * <p>The handlers block until the test releases them, however long the test takes on a loaded
 * machine; {@link #tearDown()} always does.</p>
 */
@Timeout(120)
class Http2HandlersOutliveConnectionTest {

    /** The SETTINGS_MAX_CONCURRENT_STREAMS the server advertises. */
    private static final int MAX_CONCURRENT_STREAMS = 100;

    /** The system property that sets, or turns off, the handlers a peer may leave behind for free. */
    private static final String ORPHANS_PER_PEER = "io.vidocq.chappe.http2.orphanedHandlersPerPeer";

    /** How long a wait for the server may take, on a loaded machine. */
    private static final long PATIENCE_NANOS = TimeUnit.SECONDS.toNanos(30);

    private Server server;
    private final CountDownLatch hold = new CountDownLatch(1);
    private final AtomicInteger running = new AtomicInteger();

    @AfterEach
    void tearDown() {
        hold.countDown();
        if (server != null) server.stop();
    }

    private int start() {
        server = Server.builder()
                .port(0)
                .idleTimeout(Duration.ofSeconds(60))
                .handler(request -> {
                    if (!"/hold".equals(request.path())) return Response.ok("alive");
                    running.incrementAndGet();
                    try {
                        hold.await(); // released by the test, or by tearDown
                        return Response.ok("held");
                    } finally {
                        running.decrementAndGet();
                    }
                })
                .build();
        server.start();
        return server.port();
    }

    /**
     * Five connections in a row, one at a time, each opening 100 streams on a handler that blocks,
     * then closing. The first two run all their handlers: a client that loses a connection full of
     * running calls and reconnects is served at once. From the third on, the 200 handlers the peer
     * left behind fill its place, and every new stream is refused (REFUSED_STREAM, which a client
     * may retry). Before the fix, the five connections ran 500 handlers.
     */
    @Test
    void aPeerThatKeepsClosingItsConnectionsRunsNoMoreHandlersThanTwiceTheLimit() throws Exception {
        int port = start();
        for (int round = 0; round < 5; round++) {
            assertEquals(
                    round < 2 ? 0 : MAX_CONCURRENT_STREAMS,
                    openHoldAndClose(port, Math.min(round + 1, 2) * MAX_CONCURRENT_STREAMS),
                    "streams refused on connection " + (round + 1));
        }
        awaitRunning(2 * MAX_CONCURRENT_STREAMS);

        // Once those handlers end, the peer is served again.
        hold.countDown();
        awaitRunning(0);
        assertServedEventually(port);
    }

    /**
     * A client of a peer whose ended connections left 200 handlers running retries the streams it
     * gets refused, 100 at a time, the SETTINGS_MAX_CONCURRENT_STREAMS it was given. It is
     * refused, not cut: a refusal it did not cause counts against no budget of its connection. Before
     * the fix, its connection ended with GOAWAY(ENHANCE_YOUR_CALM) after about 1,000 refusals.
     */
    @Test
    void aClientRetryingStreamsRefusedForItsPeerIsNotCut() throws Exception {
        int port = start();
        openHoldAndClose(port, MAX_CONCURRENT_STREAMS);
        openHoldAndClose(port, 2 * MAX_CONCURRENT_STREAMS);
        try (var h2 = H2TestConnection.open(port)) {
            int streamId = 1;
            for (int batch = 0; batch < 15; batch++) {
                for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++, streamId += 2) {
                    h2.headers(streamId, true, requestHeaders("GET", "/hold"));
                }
                assertEquals(MAX_CONCURRENT_STREAMS, refusedUntilPingAck(h2), "streams refused in batch " + batch);
            }
        }
    }

    /**
     * A refusal the client did not cause costs it nothing, up to a generous bound: a peer whose ended
     * connections left 200 handlers running, and that sends 30,000 streams it knows are refused, is
     * cut with GOAWAY(ENHANCE_YOUR_CALM). Before the fix, each was answered with RST_STREAM, for free.
     */
    @Test
    void aFloodOfStreamsRefusedForItsPeerEndsTheConnection() throws Exception {
        int port = start();
        openHoldAndClose(port, MAX_CONCURRENT_STREAMS);
        openHoldAndClose(port, 2 * MAX_CONCURRENT_STREAMS);
        try (var h2 = H2TestConnection.open(port)) {
            var goaway = new AtomicReference<Frame>();
            var ended = new CountDownLatch(1);
            var stop = new AtomicBoolean();
            Thread reader = Thread.ofVirtual().start(() -> {
                try {
                    while (!stop.get()) {
                        Frame f = h2.poll(100);
                        if (f != null && f.type() == TYPE_GOAWAY) goaway.compareAndSet(null, f);
                    }
                } catch (IOException _) {
                    ended.countDown(); // EOF or reset: the server closed the connection
                }
            });
            int streamId = 1;
            try {
                for (int batch = 0; batch < 300 && ended.getCount() > 0; batch++) {
                    for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++, streamId += 2) {
                        h2.headers(streamId, true, requestHeaders("GET", "/hold"));
                    }
                    h2.flush();
                }
            } catch (IOException _) {
                // broken pipe: the server closed the connection under the flood
            }
            boolean closed = ended.await(30, TimeUnit.SECONDS);
            stop.set(true);
            reader.join();
            assertTrue(closed, (streamId / 2) + " streams refused, and the connection lives on");
            if (goaway.get() != null)
                assertEquals(ENHANCE_YOUR_CALM, goaway.get().goawayErrorCode());
        }
    }

    /**
     * A client that cancels its 100 calls, whose handlers run on, then retries one call at a time
     * as each is refused, 2,000 times: refused, not cut, and served once the handlers return. Before
     * the fix, the running handlers counted as the client being at its limit, and its connection
     * ended after about 1,000 refusals.
     */
    @Test
    void aClientRetryingOneCallAtATimeAfterCancellingItsCallsIsNotCut() throws Exception {
        int port = start();
        try (var h2 = H2TestConnection.open(port)) {
            for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++)
                h2.headers(1 + 2 * i, true, requestHeaders("GET", "/hold"));
            assertEquals(0, refusedUntilPingAck(h2));
            awaitRunning(MAX_CONCURRENT_STREAMS);
            for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++) {
                h2.frame(TYPE_RST_STREAM, 0, 1 + 2 * i, new byte[] {0, 0, 0, (byte) CANCEL});
            }
            // Each retry waits for its own refusal: a PING per retry would spend the PING budget.
            int streamId = 1 + 2 * MAX_CONCURRENT_STREAMS;
            for (int retry = 0; retry < 2_000; retry++, streamId += 2) {
                h2.headers(streamId, true, requestHeaders("GET", "/hold"));
                h2.flush();
                Frame f;
                do {
                    f = h2.read();
                    if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ") at retry " + retry);
                } while (f.streamId() != streamId);
                assertEquals(TYPE_RST_STREAM, f.type(), "retry " + retry);
                assertEquals(REFUSED_STREAM, f.errorCode(), "retry " + retry);
            }
            hold.countDown();
            awaitRunning(0);
            for (; ; streamId += 2) {
                h2.headers(streamId, true, requestHeaders("GET", "/echo"));
                h2.flush();
                Frame f;
                do {
                    f = h2.read();
                    if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
                } while (f.streamId() != streamId);
                if (f.type() == TYPE_RST_STREAM) continue; // a handler not yet out of its place
                assertEquals("200", f.headers().get(":status"));
                return;
            }
        }
    }

    /**
     * The system property {@code io.vidocq.chappe.http2.orphanedHandlersPerPeer=off}, read when the
     * server is built, turns the charge off: a peer behind which many clients share one address (a
     * proxy) is never refused for the handlers its ended connections left running.
     */
    @Test
    void theChargeCanBeTurnedOff() throws Exception {
        String previous = System.getProperty(ORPHANS_PER_PEER);
        System.setProperty(ORPHANS_PER_PEER, "off");
        int port;
        try {
            port = start();
        } finally {
            if (previous == null) System.clearProperty(ORPHANS_PER_PEER);
            else System.setProperty(ORPHANS_PER_PEER, previous);
        }
        for (int round = 0; round < 3; round++) {
            assertEquals(
                    0,
                    openHoldAndClose(port, (round + 1) * MAX_CONCURRENT_STREAMS),
                    "streams refused on connection " + (round + 1));
        }
    }

    /**
     * Opens a connection, opens 100 streams on the blocking handler, waits until {@code running}
     * handlers run, then ends the connection and waits for the server to close it.
     *
     * @return how many of the 100 streams were refused
     */
    private int openHoldAndClose(int port, int running) throws IOException {
        try (var h2 = H2TestConnection.open(port)) {
            for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++) {
                h2.headers(1 + 2 * i, true, requestHeaders("GET", "/hold"));
            }
            int refused = refusedUntilPingAck(h2);
            // Every handler admitted is at work before the close: one whose thread had not run
            // yet would see its stream cancelled and skip the application.
            awaitRunning(running);
            h2.endAndAwaitServerClose();
            return refused;
        }
    }

    /** Sends PING and reads up to its ACK: the RST_STREAM(REFUSED_STREAM) frames on the way are counted. */
    private static int refusedUntilPingAck(H2TestConnection h2) throws IOException {
        h2.frame(TYPE_PING, 0, 0, new byte[8]);
        h2.flush();
        int refused = 0;
        while (true) {
            Frame f = h2.read();
            if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
            if (f.type() == TYPE_RST_STREAM) {
                assertEquals(REFUSED_STREAM, f.errorCode(), "RST_STREAM error on stream " + f.streamId());
                refused++;
            }
            if (f.type() == TYPE_PING && (f.flags() & FLAG_ACK) != 0) return refused;
        }
    }

    /** Waits until exactly {@code expected} handlers run. */
    private void awaitRunning(int expected) {
        long deadline = System.nanoTime() + PATIENCE_NANOS;
        while (running.get() != expected && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
        assertEquals(expected, running.get(), "handlers running");
    }

    /**
     * A new connection's stream is served. A handler gives its place back just after it returns, so
     * a refused stream is retried on the same connection.
     */
    private static void assertServedEventually(int port) throws IOException {
        try (var h2 = H2TestConnection.open(port)) {
            long deadline = System.nanoTime() + PATIENCE_NANOS;
            for (int streamId = 1; System.nanoTime() < deadline; streamId += 2) {
                h2.headers(streamId, true, requestHeaders("GET", "/echo"));
                h2.flush();
                Frame f;
                do {
                    f = h2.read();
                } while (f.streamId() != streamId);
                if (f.type() == TYPE_RST_STREAM) {
                    assertEquals(REFUSED_STREAM, f.errorCode());
                    continue;
                }
                assertEquals(TYPE_HEADERS, f.type());
                assertEquals("200", f.headers().get(":status"));
                return;
            }
            fail("the peer is still refused once its handlers ended");
        }
    }
}
