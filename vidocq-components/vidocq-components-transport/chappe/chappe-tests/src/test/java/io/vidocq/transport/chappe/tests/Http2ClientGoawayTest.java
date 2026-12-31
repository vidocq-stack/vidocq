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

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A client's {@code GOAWAY(NO_ERROR)} shuts the connection down gracefully (RFC 9113 §6.8): the streams it already
 * opened are served to their end, and the connection lives on until the client closes it (BUG-20261209-114). Before
 * the fix the server ended the connection on receipt and cancelled the streams in flight, so a client that shuts
 * down gracefully (grpc-java and Netty send GOAWAY, then wait for their streams) lost its pending responses. A
 * {@code GOAWAY} with an error code still ends the connection at once: the client is closing it.
 */
@Timeout(60)
class Http2ClientGoawayTest {

    private static final int TYPE_PING_FRAME = 0x6;

    private Server server;
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch hold = new CountDownLatch(1);

    @BeforeEach
    void start() {
        server = Server.builder()
                .port(0)
                .idleTimeout(Duration.ofSeconds(60))
                .handler(request -> {
                    if (!"/hold".equals(request.path())) return Response.ok("alive");
                    entered.countDown();
                    try {
                        hold.await(); // released by the test, or by tearDown
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    return Response.ok("held");
                })
                .build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        hold.countDown();
        if (server != null) server.stop();
    }

    @Test
    void aStreamInFlightIsServedAfterTheClientsGoaway() throws Exception {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, requestHeaders("GET", "/hold"));
            h2.flush();
            assertTrue(entered.await(30, TimeUnit.SECONDS), "the handler must start");

            // GOAWAY(NO_ERROR): the client opens no new stream and waits for stream 1. The PING after it shows
            // the server still reads the connection once the GOAWAY is handled.
            h2.together(() -> {
                h2.frame(TYPE_GOAWAY, 0, 0, goaway(0, NO_ERROR));
                h2.frame(TYPE_PING_FRAME, 0, 0, new byte[8]);
            });
            awaitPingAck(h2);

            hold.countDown();
            assertEquals(new Reply("200", "held"), h2.reply(1));
        }
    }

    @Test
    void aGoawayWithAnErrorEndsTheConnectionAtOnce() throws Exception {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, requestHeaders("GET", "/hold"));
            h2.flush();
            assertTrue(entered.await(30, TimeUnit.SECONDS), "the handler must start");

            h2.frame(TYPE_GOAWAY, 0, 0, goaway(0, PROTOCOL_ERROR));
            h2.flush();

            assertDoesNotThrow(() -> readUntilClosed(h2), "the server closes the connection");
        }
    }

    /**
     * A GOAWAY on a stream other than 0 is a connection error PROTOCOL_ERROR (RFC 9113 §6.8). Once a GOAWAY(NO_ERROR)
     * no longer ended the connection, one on stream 1 was taken as a graceful shutdown and the PING after it
     * acknowledged (BUG-20261209-114). Both frames go in one write, so the server has read the PING when it closes and
     * no reset discards its GOAWAY.
     */
    @Test
    void aGoawayOnAStreamIsAConnectionError() throws Exception {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.together(() -> {
                h2.frame(TYPE_GOAWAY, 0, 1, goaway(0, NO_ERROR));
                h2.frame(TYPE_PING_FRAME, 0, 0, new byte[8]);
            });
            while (true) {
                Frame f = h2.read();
                if (f.type() == TYPE_PING_FRAME && (f.flags() & FLAG_ACK) != 0) fail("the PING was acknowledged");
                if (f.type() == TYPE_GOAWAY) {
                    assertEquals(PROTOCOL_ERROR, f.goawayErrorCode());
                    return;
                }
            }
        }
    }

    /** A GOAWAY payload: the last stream id, then the error code (RFC 9113 §6.8). */
    private static byte[] goaway(int lastStreamId, int errorCode) {
        return ByteBuffer.allocate(8).putInt(lastStreamId).putInt(errorCode).array();
    }

    /** Reads up to the acknowledgement of a PING; the end of the connection fails. */
    private static void awaitPingAck(H2TestConnection h2) throws IOException {
        while (true) {
            Frame f = h2.read();
            if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ") instead of the PING ACK");
            if (f.type() == TYPE_PING_FRAME && (f.flags() & FLAG_ACK) != 0) return;
        }
    }

    /** Reads frames, a GOAWAY included, until the server closes the connection; a read past 5 s fails. */
    private static void readUntilClosed(H2TestConnection h2) throws IOException {
        try {
            while (true) h2.read();
        } catch (EOFException | SocketException _) {
            // the server closed the connection (FIN, or a reset)
        }
    }
}
