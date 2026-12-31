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

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A HEADERS frame that opens or continues a stream the server does not serve costs it work and serves no request: on a
 * stream the server reset, and on a stream the client opens once the server asked for a graceful end with a {@code
 * GOAWAY}. Each counts against the budget of frames that serve no request (RFC 9113 §10.5), and a client past it ends
 * with {@code GOAWAY(ENHANCE_YOUR_CALM)}. The header block is still decoded: it may update the HPACK dynamic table the
 * next requests refer to (BUG-20261219-19).
 */
@Timeout(60)
class Http2UnservedStreamBudgetTest {

    /** 20 batches of 1,000 frames: far above the budget of a connection, and what a client sends in a test. */
    private static final int BATCHES = 20;

    private static final int BATCH = 1_000;

    private Server server;

    /** What the handler of a held stream waits for: released by the test, or by {@link #tearDown()}. */
    private final CountDownLatch hold = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        hold.countDown();
        if (server != null) server.stop();
    }

    private void start(Server.Builder builder) {
        server = builder.port(0).build();
        server.start();
    }

    /** {@code /early} answers without reading its body, {@code /hold} waits for {@link #hold}, {@code /marker} echoes. */
    private Response answer(Request request) throws Exception {
        if ("/hold".equals(request.path())) {
            hold.await();
            return Response.ok("held");
        }
        if ("/marker".equals(request.path()))
            return Response.ok(request.headers().firstOrNull("x-marker"));
        return Response.ok("answered");
    }

    /**
     * A stream the server reset: the request has no END_STREAM and the handler answers without reading its body, so the
     * server ends the stream with RST_STREAM(NO_ERROR) and remembers it.
     */
    private static void resetOneStream(H2TestConnection h2) throws IOException {
        h2.headers(1, false, requestHeaders("POST", "/early"));
        h2.flush();
        h2.await(TYPE_RST_STREAM, 1);
    }

    /** HEADERS the client may still send for a stream the server reset: they cross its RST_STREAM. */
    @Test
    void aFloodOfHeadersOnAResetStreamEndsTheConnection() throws Exception {
        start(Server.builder().handler(this::answer));
        try (var h2 = H2TestConnection.open(server.port())) {
            resetOneStream(h2);
            assertFloodEndsTheConnection(h2, () -> h2.headers(1, true, requestHeaders("GET", "/")), null);
        }
    }

    /** One of them is what a real client does when it did not see the reset in time: nothing ends. */
    @Test
    void aFewHeadersOnAResetStreamAreIgnoredAndTheTableStaysInStep() throws Exception {
        start(Server.builder().handler(this::answer));
        try (var h2 = H2TestConnection.open(server.port())) {
            resetOneStream(h2);
            // The block inserts x-marker into the decoder table, though the stream it names is not served.
            for (int i = 0; i < 3; i++) {
                h2.headers(1, true, concat(requestHeaders("GET", "/"), literalWithIndexing("x-marker", "m" + i)));
            }
            h2.flush();

            h2.headers(3, true, concat(requestHeaders("GET", "/marker"), indexed(62)));
            h2.flush();
            assertEquals(new Reply("200", "m2"), h2.reply(3));
        }
    }

    /** A stream the client opens after the GOAWAY of a graceful stop is refused, one by one, within the budget. */
    @Test
    void aFewStreamsOpenedAfterTheStopAreRefusedAndTheTableStaysInStep() throws Exception {
        var entered = new CountDownLatch(1);
        start(Server.builder().shutdownGracePeriod(Duration.ofSeconds(20)).handler(request -> {
            if ("/hold".equals(request.path())) entered.countDown();
            return answer(request);
        }));
        try (var h2 = H2TestConnection.open(server.port())) {
            stopWithOneStreamInFlight(h2, entered);

            for (int i = 0; i < 10; i++) {
                int id = 3 + 2 * i;
                h2.headers(
                        id, true, concat(requestHeaders("GET", "/marker"), literalWithIndexing("x-marker", "m" + i)));
                h2.flush();
                assertEquals(REFUSED_STREAM, h2.await(TYPE_RST_STREAM, id).errorCode());
            }
            // The refused blocks were decoded: index 62 is the last field they inserted.
            h2.headers(23, true, concat(requestHeaders("GET", "/marker"), indexed(62)));
            h2.flush();
            assertEquals(REFUSED_STREAM, h2.await(TYPE_RST_STREAM, 23).errorCode());
            hold.countDown();
            assertEquals("held", h2.reply(1).body());
        }
    }

    /**
     * A client that ignores the GOAWAY of a graceful stop and keeps opening streams: each is decoded and refused with a
     * flushed RST_STREAM, and no budget bounded them until the grace period ended.
     */
    @Test
    void aFloodOfStreamsOpenedAfterTheStopEndsTheConnection() throws Exception {
        var entered = new CountDownLatch(1);
        start(Server.builder().shutdownGracePeriod(Duration.ofSeconds(30)).handler(request -> {
            if ("/hold".equals(request.path())) entered.countDown();
            return answer(request);
        }));
        try (var h2 = H2TestConnection.open(server.port())) {
            stopWithOneStreamInFlight(h2, entered);

            var next = new AtomicInteger(3);
            assertFloodEndsTheConnection(
                    h2, () -> h2.headers(next.getAndAdd(2), true, requestHeaders("GET", "/")), ENHANCE_YOUR_CALM);
        }
    }

    /** Stream 1 runs a held handler, then the server is asked to stop: its GOAWAY(NO_ERROR) is read. */
    private void stopWithOneStreamInFlight(H2TestConnection h2, CountDownLatch entered) throws Exception {
        h2.headers(1, true, requestHeaders("GET", "/hold"));
        h2.flush();
        assertTrue(entered.await(30, TimeUnit.SECONDS), "the handler must start");
        Thread.ofVirtual().start(server::stop);
        Frame goaway = h2.poll(10_000);
        assertNotNull(goaway, "a GOAWAY at once");
        assertEquals(TYPE_GOAWAY, goaway.type());
        assertEquals(NO_ERROR, goaway.goawayErrorCode());
    }

    /**
     * Writes {@code frame} up to {@code BATCHES * BATCH} times and expects the server to end the connection; the last
     * GOAWAY it sent, if any, carries {@code error} when that is not null.
     */
    private static void assertFloodEndsTheConnection(H2TestConnection h2, Frames frame, Integer error)
            throws Exception {
        var goaway = new AtomicReference<Frame>();
        var ended = new CountDownLatch(1);
        var stop = new AtomicBoolean();
        Thread reader = Thread.ofVirtual().start(() -> {
            try {
                while (!stop.get()) {
                    Frame f = h2.poll(100);
                    if (f != null && f.type() == TYPE_GOAWAY) goaway.set(f);
                }
            } catch (IOException _) {
                ended.countDown(); // EOF or reset: the server closed the connection
            }
        });
        try {
            for (int batch = 0; batch < BATCHES && ended.getCount() > 0; batch++) {
                for (int i = 0; i < BATCH; i++) frame.write();
                h2.flush();
            }
        } catch (IOException _) {
            // broken pipe: the server closed the connection under the flood
        }
        boolean closed = ended.await(5, TimeUnit.SECONDS);
        stop.set(true);
        reader.join();
        assertTrue(closed, BATCHES * BATCH + " frames, and the connection lives on");
        if (error != null) {
            assertNotNull(goaway.get(), "a GOAWAY says why");
            assertEquals(error, goaway.get().goawayErrorCode());
        } else if (goaway.get() != null) {
            assertEquals(ENHANCE_YOUR_CALM, goaway.get().goawayErrorCode());
        }
    }
}
