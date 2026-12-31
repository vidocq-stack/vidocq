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
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The limits a peer's SETTINGS set and the frames read against them (RFC 9113 §4.2, §6.5.2,
 * §6.9.2): a frame past the size the server advertised, and a SETTINGS value out of its range, end
 * the connection with the error code the RFC names instead of stalling a thread forever
 * (BUG-20261203-15). Each wait is bounded: a server that hangs fails the test.
 */
@Timeout(60)
class Http2PeerSettingsLimitsTest {

    private static final int SETTINGS_ENABLE_PUSH = 0x2;
    private static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;
    private static final int SETTINGS_MAX_FRAME_SIZE = 0x5;
    private static final int FRAME_SIZE_ERROR = 0x6;

    /** The SETTINGS_MAX_FRAME_SIZE the server advertises (RFC 9113 §6.5.2 initial value). */
    private static final int ADVERTISED_MAX_FRAME_SIZE = 16_384;

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    private int start(Handler handler) {
        server = Server.builder().port(0).handler(handler).build();
        server.start();
        return server.port();
    }

    // --- A: frames read against the limit the server advertised -------------------------------

    /**
     * A client may announce that it accepts frames of 1 MiB: that bounds what the server sends, not
     * what it reads. A frame past the 16,384 bytes the server advertised is a FRAME_SIZE_ERROR (RFC
     * 9113 §4.2), even when it fits the client's own limit. Before the fix the server read it
     * against the client's limit, and its frame reader spun forever on a full 16 KiB buffer.
     */
    @Test
    void aFramePastTheAdvertisedMaxFrameSizeIsAFrameSizeError() throws IOException {
        int port = start(_ -> Response.ok("hello"));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_MAX_FRAME_SIZE, 1 << 20))) {
            // an extension frame type, ignored when it fits: only its length is at stake
            h2.frame(0xFA, 0, 0, new byte[ADVERTISED_MAX_FRAME_SIZE + 4_000]);
            h2.flush();

            Frame goaway = awaitGoaway(h2);
            assertEquals(FRAME_SIZE_ERROR, goaway.goawayErrorCode());
        }
    }

    /** The same past the limit on a DATA frame of an open stream: the read must not spin either. */
    @Test
    void aDataFramePastTheAdvertisedMaxFrameSizeIsAFrameSizeError() throws IOException {
        int port =
                start(request -> Response.ok(String.valueOf(drain(request.body().asInputStream()))));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_MAX_FRAME_SIZE, 1 << 20))) {
            h2.headers(1, false, requestHeaders("POST", "/"));
            h2.data(1, true, new byte[ADVERTISED_MAX_FRAME_SIZE + 1]);
            h2.flush();

            Frame goaway = awaitGoaway(h2);
            assertEquals(FRAME_SIZE_ERROR, goaway.goawayErrorCode());
        }
    }

    /** A frame of exactly the advertised size fits the read buffer and is served. */
    @Test
    void aFrameOfTheAdvertisedMaxFrameSizeIsServed() throws IOException {
        int port =
                start(request -> Response.ok(String.valueOf(drain(request.body().asInputStream()))));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_MAX_FRAME_SIZE, 1 << 20))) {
            h2.headers(1, false, requestHeaders("POST", "/"));
            h2.data(1, true, new byte[ADVERTISED_MAX_FRAME_SIZE]);
            h2.flush();

            Reply reply = h2.reply(1);
            assertEquals("200", reply.status());
            assertEquals(String.valueOf(ADVERTISED_MAX_FRAME_SIZE), reply.body());
        }
    }

    // --- B: SETTINGS_MAX_FRAME_SIZE out of its range ------------------------------------------

    /**
     * SETTINGS_MAX_FRAME_SIZE must lie between 2^14 and 2^24-1: any other value is a connection
     * error PROTOCOL_ERROR (RFC 9113 §6.5.2). Before the fix the value was stored as is: with 0, or
     * 2^31 and more (negative as an {@code int}), every response thread with a body to send spun in
     * the flow-control wait, able neither to send nor to park, and the response never ended.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, ADVERTISED_MAX_FRAME_SIZE - 1, 1 << 24, 0x8000_0000, 0xFFFF_FFFF})
    void aMaxFrameSizeOutOfRangeIsAProtocolError(int value) throws IOException {
        int port = start(_ -> Response.ok("hello"));
        try (var h2 = connect(port)) {
            h2.together(() -> {
                h2.preface();
                h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_MAX_FRAME_SIZE, value));
                // A request right behind it: before the fix its response never ended.
                h2.headers(1, true, requestHeaders("GET", "/"));
            });

            Frame goaway = awaitGoawayRefusingTheSettings(h2, 1);
            assertEquals(PROTOCOL_ERROR, goaway.goawayErrorCode());
        }
    }

    /**
     * The stall itself, end to end: a response under way when SETTINGS_MAX_FRAME_SIZE 0 (or 2^31)
     * arrives must end, or the connection must, within the read timeout. Before the fix the
     * SETTINGS were acknowledged, the response HEADERS left, then its DATA never did: the response
     * thread spun in the flow-control wait, able neither to send nor to park.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 0x8000_0000})
    void aBrokenMaxFrameSizeDoesNotStallAResponseUnderWay(int value) throws Exception {
        var release = new CountDownLatch(1);
        int port = start(_ -> {
            release.await(20, TimeUnit.SECONDS);
            return Response.ok("hello");
        });
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            // Nothing follows it: the old server read every frame against this value, and refused them all.
            h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_MAX_FRAME_SIZE, value));
            h2.flush();

            Frame answer = h2.read();
            while (answer.type() != TYPE_GOAWAY && answer.type() != TYPE_SETTINGS) answer = h2.read();
            release.countDown();
            if (answer.type() == TYPE_GOAWAY) {
                assertEquals(PROTOCOL_ERROR, answer.goawayErrorCode());
                return;
            }
            // The SETTINGS were acknowledged: the response must still end.
            while (true) {
                Frame f;
                try {
                    f = h2.read();
                } catch (SocketTimeoutException e) {
                    throw new AssertionError("the server stalled: stream 1 never ended and no GOAWAY came", e);
                }
                if (f.type() == TYPE_GOAWAY || (f.streamId() == 1 && f.endStream())) {
                    fail("SETTINGS_MAX_FRAME_SIZE " + Integer.toUnsignedString(value) + " was acknowledged");
                }
            }
        } finally {
            release.countDown();
        }
    }

    /** The bounds of the range are accepted. */
    @ParameterizedTest
    @ValueSource(ints = {ADVERTISED_MAX_FRAME_SIZE, (1 << 24) - 1})
    void aMaxFrameSizeAtTheBoundsOfItsRangeIsAccepted(int value) throws IOException {
        int port = start(_ -> Response.ok("hello"));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_MAX_FRAME_SIZE, value))) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();

            Reply reply = h2.reply(1);
            assertEquals("200", reply.status());
            assertEquals("hello", reply.body());
        }
    }

    // --- C: the other values a peer's SETTINGS bound -------------------------------------------

    /** SETTINGS_INITIAL_WINDOW_SIZE above 2^31-1 is a connection error FLOW_CONTROL_ERROR (§6.5.2). */
    @ParameterizedTest
    @ValueSource(ints = {0x8000_0000, 0xFFFF_FFFF})
    void anInitialWindowSizeAbove2To31Minus1IsAFlowControlError(int value) throws IOException {
        int port = start(_ -> Response.ok("hello"));
        try (var h2 = connect(port)) {
            h2.together(() -> {
                h2.preface();
                h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_INITIAL_WINDOW_SIZE, value));
                h2.headers(1, true, requestHeaders("GET", "/"));
            });

            Frame goaway = awaitGoawayRefusingTheSettings(h2, 1);
            assertEquals(FLOW_CONTROL_ERROR, goaway.goawayErrorCode());
        }
    }

    /** SETTINGS_ENABLE_PUSH other than 0 or 1 is a connection error PROTOCOL_ERROR (§6.5.2). */
    @ParameterizedTest
    @ValueSource(ints = {2, 0xFFFF_FFFF})
    void anEnablePushOtherThan0Or1IsAProtocolError(int value) throws IOException {
        int port = start(_ -> Response.ok("hello"));
        try (var h2 = connect(port)) {
            h2.preface();
            h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_ENABLE_PUSH, value));
            h2.flush();

            Frame goaway = awaitGoawayRefusingTheSettings(h2, -1);
            assertEquals(PROTOCOL_ERROR, goaway.goawayErrorCode());
        }
    }

    /**
     * A change of SETTINGS_INITIAL_WINDOW_SIZE that takes an open stream's send window past 2^31-1
     * is a connection error FLOW_CONTROL_ERROR (§6.9.2). Before the fix the sum wrapped around in
     * an {@code int}: the window turned negative, and the response stalled.
     */
    @Test
    void aWindowSizeChangeThatOverflowsAStreamWindowIsAFlowControlError() throws Exception {
        var release = new CountDownLatch(1);
        int port = start(_ -> {
            release.await(20, TimeUnit.SECONDS);
            return Response.ok("hello");
        });
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            // the stream's send window: 65,535 + (2^31-1 - 65,535) = 2^31-1, the maximum
            h2.frame(
                    TYPE_WINDOW_UPDATE,
                    0,
                    1,
                    ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE - 65_535).array());
            // one more byte through the initial window size: past the maximum
            h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_INITIAL_WINDOW_SIZE, 65_536));
            h2.flush();

            Frame goaway = awaitGoaway(h2);
            assertEquals(FLOW_CONTROL_ERROR, goaway.goawayErrorCode());
        } finally {
            release.countDown();
        }
    }

    /**
     * A change of SETTINGS_INITIAL_WINDOW_SIZE that leaves a stream window above 2^30 but within
     * 2^31-1 is legal: the stream is served. Before the fix any window past 2^30-1 reset the stream.
     */
    @Test
    void aWindowSizeChangeWithinTheMaximumKeepsTheStream() throws Exception {
        var release = new CountDownLatch(1);
        int port = start(_ -> {
            release.await(20, TimeUnit.SECONDS);
            return Response.ok("hello");
        });
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.frame(
                    TYPE_WINDOW_UPDATE,
                    0,
                    1,
                    ByteBuffer.allocate(4).putInt(1 << 30).array());
            h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_INITIAL_WINDOW_SIZE, 65_536));
            h2.flush();

            Frame ack = h2.await(TYPE_SETTINGS, 0);
            assertEquals(FLAG_ACK, ack.flags() & FLAG_ACK, "the SETTINGS change is acknowledged");
            release.countDown();
            Reply reply = h2.reply(1);
            assertEquals("200", reply.status());
            assertEquals("hello", reply.body());
        } finally {
            release.countDown();
        }
    }

    // --- Helpers --------------------------------------------------------------------------------

    private static H2TestConnection connect(int port) throws IOException {
        var socket = new Socket();
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5_000);
        socket.setSoTimeout(5_000);
        return H2TestConnection.over(socket);
    }

    /** Reads up to a GOAWAY; a read that times out (the server hung) fails, and so does the end of the stream. */
    private static Frame awaitGoaway(H2TestConnection h2) throws IOException {
        while (true) {
            Frame f = h2.read();
            if (f.type() == TYPE_GOAWAY) return f;
        }
    }

    /**
     * Reads up to the GOAWAY that refuses the client's SETTINGS: the server must neither acknowledge
     * them nor answer {@code streamId} (none when negative) before it.
     */
    private static Frame awaitGoawayRefusingTheSettings(H2TestConnection h2, int streamId) throws IOException {
        while (true) {
            Frame f;
            try {
                f = h2.read();
            } catch (EOFException | SocketException e) {
                throw new AssertionError("the connection ended without a GOAWAY", e);
            }
            if (f.type() == TYPE_GOAWAY) return f;
            if (f.type() == TYPE_SETTINGS && (f.flags() & FLAG_ACK) != 0) {
                fail("the server acknowledged SETTINGS it must refuse");
            }
            if (streamId > 0 && f.streamId() == streamId && f.endStream()) {
                fail("the server answered a request sent after SETTINGS it must refuse");
            }
        }
    }

    private static long drain(InputStream in) throws IOException {
        long total = 0;
        byte[] buf = new byte[8_192];
        int n;
        while ((n = in.read(buf)) != -1) total += n;
        return total;
    }
}
