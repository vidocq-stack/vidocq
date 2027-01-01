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
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.grpc.GrpcHandler;
import io.vidocq.transport.chappe.grpc.GrpcRoutes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Frames that make the server work and serve no request (BUG-20261204-03, the CVE-2019-9512 to 9518
 * class): PING and SETTINGS, which it acknowledges; DATA frames that carry no byte, which flow
 * control does not bound; DATA on a closed stream the server no longer remembers, which it answers
 * with RST_STREAM. A peer that keeps sending them ends with GOAWAY(ENHANCE_YOUR_CALM); the traffic
 * of a real client (keep-alive and BDP pings, a body in many small DATA frames) is not cut.
 */
@Timeout(60)
class Http2ControlFrameFloodTest {

    /** 20 batches of 1,000 frames: far more than a client sends in the few seconds a test takes. */
    private static final int BATCHES = 20;

    private static final int BATCH = 1_000;

    private static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;

    private Server server;
    private final CountDownLatch hold = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        hold.countDown();
        if (server != null) server.stop();
    }

    private int start(Handler handler) {
        server = Server.builder().port(0).handler(handler).build();
        server.start();
        return server.port();
    }

    /** Serves {@code handler} as a gRPC route on {@code /svc/M}. */
    private void startGrpc(GrpcHandler handler) {
        start(Router.builder().add(GrpcRoutes.grpc("/svc/M", handler)).build());
    }

    private static byte[] grpcRequest() {
        return requestHeaders("POST", "/svc/M", "content-type", "application/grpc", "te", "trailers");
    }

    /**
     * {@code /hold} waits for {@link #hold}, released by the test or by {@link #tearDown()}, without
     * reading its body; any other path answers its body's length.
     */
    private Response holdOrCount(io.vidocq.transport.chappe.api.Request request) throws Exception {
        if ("/hold".equals(request.path())) {
            hold.await();
            return Response.ok("held");
        }
        if (request.body() == null) return Response.ok("0");
        return Response.ok(String.valueOf(request.body().asInputStream().readAllBytes().length));
    }

    // --- floods --------------------------------------------------------------------------------

    /** CVE-2019-9512: each PING costs the server an acknowledgement. Before the fix 20,000 were all answered. */
    @Test
    void aFloodOfPingsEndsTheConnection() throws Exception {
        int port = start(this::holdOrCount);
        try (var h2 = H2TestConnection.open(port)) {
            assertFloodEndsTheConnection(h2, () -> h2.frame(TYPE_PING, 0, 0, new byte[8]));
        }
    }

    /**
     * A GOAWAY(NO_ERROR) leaves the connection open (BUG-20261209-114), and each one costs the server a frame of up to
     * SETTINGS_MAX_FRAME_SIZE of debug data: every GOAWAY after the first counts against the budget. Before that,
     * 20,000 of them left the connection alive.
     */
    @Test
    void aFloodOfGoawaysEndsTheConnection() throws Exception {
        int port = start(this::holdOrCount);
        try (var h2 = H2TestConnection.open(port)) {
            assertFloodEndsTheConnection(h2, () -> h2.frame(TYPE_GOAWAY, 0, 0, new byte[8]));
        }
    }

    /** CVE-2019-9515: each SETTINGS costs the server an acknowledgement. */
    @Test
    void aFloodOfSettingsEndsTheConnection() throws Exception {
        int port = start(this::holdOrCount);
        try (var h2 = H2TestConnection.open(port)) {
            assertFloodEndsTheConnection(h2, () -> h2.frame(TYPE_SETTINGS, 0, 0, new byte[0]));
        }
    }

    /** CVE-2019-9518: an empty DATA frame consumes no flow-control window, so nothing else bounds a run of them. */
    @Test
    void aFloodOfEmptyDataFramesEndsTheConnection() throws Exception {
        int port = start(this::holdOrCount);
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, false, requestHeaders("POST", "/hold"));
            h2.flush();
            assertFloodEndsTheConnection(h2, () -> h2.data(1, false, new byte[0]));
        }
    }

    /**
     * The same flood with PADDED frames: each carries a pad length of 0 and no data, a flow-controlled byte that is
     * given back at once, so no window bounds the run either. Before, only frames of no flow-controlled byte counted.
     */
    @Test
    void aFloodOfPaddedDataFramesWithNoDataEndsTheConnection() throws Exception {
        int port = start(this::holdOrCount);
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, false, requestHeaders("POST", "/hold"));
            h2.flush();
            assertFloodEndsTheConnection(h2, () -> h2.paddedData(1, false, new byte[0], 0));
        }
    }

    /** The same on a stream the server reset: it ignores the frames, and counts them. */
    @Test
    void aFloodOfPaddedDataFramesWithNoDataOnAResetStreamEndsTheConnection() throws Exception {
        int port = start(
                _ -> Response.ok("answered")); // never reads its body: the server resets the stream once it answers
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, false, requestHeaders("POST", "/early"));
            h2.flush();
            h2.await(TYPE_RST_STREAM, 1); // RST_STREAM(NO_ERROR): the server remembers the stream as reset
            assertFloodEndsTheConnection(h2, () -> h2.paddedData(1, false, new byte[0], 0));
        }
    }

    /**
     * A padded frame that carries data, or ends its stream, is no flood: a body of 3,000 frames of one byte of data and
     * one of padding is served.
     */
    @Test
    void aBodyInPaddedFramesWithDataIsServed() throws Exception {
        int port = start(this::holdOrCount);
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, false, requestHeaders("POST", "/count"));
            for (int i = 0; i < 3_000; i++) h2.paddedData(1, false, new byte[] {7}, 1);
            h2.paddedData(1, true, new byte[0], 0);
            h2.flush();
            assertEquals("3000", h2.reply(1).body());
        }
    }

    /**
     * DATA on a closed stream the server no longer remembers (it remembers the last 256 it reset) is
     * answered with RST_STREAM(STREAM_CLOSED): cycling over 300 closed streams makes every DATA frame
     * cost the server a frame.
     */
    @Test
    void aFloodOfDataOnForgottenStreamsEndsTheConnection() throws Exception {
        int port = start(this::holdOrCount);
        try (var h2 = H2TestConnection.open(port)) {
            int streams = 300;
            for (int batch = 0; batch < streams / 100; batch++) {
                for (int i = 0; i < 100; i++) h2.headers(streamId(batch * 100 + i), true, requestHeaders("GET", "/"));
                h2.flush();
                // The responses come in any order: each stream's end is counted, whatever its id.
                for (int ended = 0; ended < 100; ) {
                    Frame f = h2.read();
                    if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
                    if (f.streamId() != 0 && f.endStream()) ended++;
                }
            }
            int[] next = {0};
            assertFloodEndsTheConnection(h2, () -> {
                h2.data(streamId(next[0]), false, new byte[] {1});
                next[0] = (next[0] + 1) % streams;
            });
        }
    }

    // --- flow control --------------------------------------------------------------------------

    /**
     * SETTINGS_INITIAL_WINDOW_SIZE raised one byte at a time opens the window of every stream at
     * once. Before the fix, each SETTINGS, one frame of the budget, made each stalled stream write
     * and flush a DATA frame of one byte: 900 per stream here. A stream now waits until its window
     * holds what is left of the write, 1 KiB, or half the peer's initial window, whichever is least:
     * about ten frames per stream.
     */
    @Test
    void aWindowRaisedOneByteAtATimeBySettingsMakesNoOneByteFrames() throws Exception {
        int streams = 10;
        int raises = 900;
        int port = start(_ -> Response.ok(Body.of(new byte[64 * 1024])));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 0))) {
            for (int i = 0; i < streams; i++) h2.headers(streamId(i), true, requestHeaders("GET", "/"));
            h2.flush();
            var dataFrames = new AtomicInteger();
            var failure = new AtomicReference<String>();
            Thread reader = Thread.ofVirtual().start(() -> {
                try {
                    for (Frame f = h2.read(); !isPingAck(f, raises); f = h2.read()) {
                        if (f.type() == TYPE_DATA) dataFrames.incrementAndGet();
                        if (f.type() == TYPE_GOAWAY || f.type() == TYPE_RST_STREAM)
                            failure.compareAndSet(null, "frame " + f.type() + " on stream " + f.streamId());
                    }
                } catch (IOException e) {
                    failure.compareAndSet(null, e.toString());
                }
            });
            for (int size = 1; size <= raises; size++) {
                h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_INITIAL_WINDOW_SIZE, size));
                if (size % 100 == 0) h2.flush();
            }
            h2.frame(TYPE_PING, 0, 0, ByteBuffer.allocate(8).putLong(raises).array());
            h2.flush();
            reader.join();
            assertNull(failure.get());
            assertTrue(dataFrames.get() <= 20 * streams, dataFrames.get() + " DATA frames for " + raises + " SETTINGS");
        }
    }

    /**
     * The connection window opened a byte at a time (Data Dribble, CVE-2019-9511) used to wake every sender parked on
     * it and make one write a DATA frame of one byte per WINDOW_UPDATE of 13 bytes. A frame now waits for the
     * connection window to hold 1 KiB, as for the stream window: of 500 such credits, at most the tails of the
     * responses' writes go out in small frames, where there were hundreds.
     */
    @Test
    void aConnectionWindowOpenedAByteAtATimeMakesNoOneByteFrames() throws Exception {
        int streams = 3;
        int port = start(_ -> Response.ok(Body.of(new byte[256 * 1024])));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 1 << 20))) {
            for (int i = 0; i < streams; i++) h2.headers(streamId(i), true, requestHeaders("GET", "/"));
            h2.flush();
            int smallFrames = 0;
            long dataBytes = 0;
            while (dataBytes < 64 * 1024 - 1_024) { // the senders have spent the connection window
                Frame f = h2.read();
                if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
                if (f.type() != TYPE_DATA) continue;
                dataBytes += f.payload().length;
                if (f.payload().length < 1_024) smallFrames++;
            }
            for (int i = 0; i < 500; i++) h2.frame(TYPE_WINDOW_UPDATE, 0, 0, increment(1));
            h2.frame(TYPE_PING, 0, 0, new byte[8]);
            h2.flush();
            for (Frame f = h2.read(); !isPingAck(f, 0); f = h2.read()) {
                if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
                if (f.type() == TYPE_DATA && f.payload().length < 1_024) smallFrames++;
            }
            assertTrue(smallFrames <= 2 * streams, smallFrames + " DATA frames under 1 KiB for 500 one-byte credits");
        }
    }

    /**
     * A run of credits that open the connection window for none of the senders waiting for it serves no request, and
     * ends the connection like any other flood. A stream's own credits are not counted: each wakes one sender, and
     * a reader that credits a byte at a time is served ({@link #aWindowOfOneByteOpenedAByteAtATimeIsServed()}).
     */
    @Test
    void aFloodOfOneByteConnectionCreditsEndsTheConnection() throws Exception {
        int streams = 3;
        int port = start(_ -> Response.ok(Body.of(new byte[256 * 1024])));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 1 << 20))) {
            for (int i = 0; i < streams; i++) h2.headers(streamId(i), true, requestHeaders("GET", "/"));
            h2.flush();
            long dataBytes = 0;
            while (dataBytes < 64 * 1024 - 1_024) {
                Frame f = h2.read();
                if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
                if (f.type() == TYPE_DATA) dataBytes += f.payload().length;
            }
            assertFloodEndsTheConnection(h2, () -> h2.frame(TYPE_WINDOW_UPDATE, 0, 0, increment(1)));
        }
    }

    /**
     * A sender parked on the connection window waits for 1 KiB of it, whatever SETTINGS_INITIAL_WINDOW_SIZE the peer
     * announces: that setting governs the windows of the streams, not the connection window, and a peer that lowers it
     * opens each stream window with one WINDOW_UPDATE (BUG-20270101-102). A credit under 1 KiB serves no sender; the
     * one that makes 1 KiB does.
     */
    @Test
    void aSenderParkedOnTheConnectionWindowKeepsItsFloorWhenTheInitialWindowIsLowered() throws Exception {
        startGrpc(call -> call.send(new byte[200_000]));
        try (var h2 = H2TestConnection.open(server.port(), setting(SETTINGS_INITIAL_WINDOW_SIZE, 1 << 20))) {
            h2.headers(1, true, grpcRequest());
            h2.flush();
            long received = spendTheConnectionWindow(h2);
            h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_INITIAL_WINDOW_SIZE, 1_000)); // a stream floor of 500
            h2.frame(TYPE_WINDOW_UPDATE, 0, 1, increment(1 << 20)); // the stream window, taken under by the new size
            h2.frame(TYPE_WINDOW_UPDATE, 0, 0, increment(500));
            assertNoData(h2);
            h2.frame(TYPE_WINDOW_UPDATE, 0, 0, increment(524));
            h2.flush();
            long expected = received + 1_024;
            while (received < expected) { // a SocketTimeoutException here: the sender never went on
                Frame f = h2.read();
                if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
                if (f.type() == TYPE_DATA) received += f.payload().length;
            }
        }
    }

    /**
     * A peer that announces SETTINGS_INITIAL_WINDOW_SIZE 1 opens each stream window once with a single WINDOW_UPDATE,
     * then credits the connection window a byte at a time: no DATA frame of a byte is sent, as when it announces
     * more (BUG-20270101-102).
     */
    @Test
    void aConnectionWindowOpenedAByteAtATimeMakesNoOneByteFramesWhateverTheInitialWindow() throws Exception {
        startGrpc(call -> call.send(new byte[200_000]));
        try (var h2 = H2TestConnection.open(server.port(), setting(SETTINGS_INITIAL_WINDOW_SIZE, 1 << 20))) {
            h2.headers(1, true, grpcRequest());
            h2.flush();
            spendTheConnectionWindow(h2);
            h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_INITIAL_WINDOW_SIZE, 1));
            h2.frame(TYPE_WINDOW_UPDATE, 0, 1, increment(1 << 20));
            for (int i = 0; i < 300; i++) h2.frame(TYPE_WINDOW_UPDATE, 0, 0, increment(1));
            assertNoData(h2);
        }
    }

    /** Reads until the server has spent the connection window; the sender then waits for 1 KiB of it. */
    private static long spendTheConnectionWindow(H2TestConnection h2) throws Exception {
        long received = 0;
        while (received < 65_535) {
            Frame f = h2.read();
            if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
            if (f.type() == TYPE_DATA) received += f.payload().length;
        }
        for (int i = 0; i < 50; i++) { // round trips that give the sender, which parks within microseconds, its time
            h2.frame(TYPE_PING, 0, 0, new byte[8]);
            h2.flush();
            for (Frame f = h2.read(); !isPingAck(f, 0); f = h2.read()) {
                if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
            }
        }
        return received;
    }

    /** Sends what is queued and a PING, and fails on a DATA frame or a GOAWAY before its ack. */
    private static void assertNoData(H2TestConnection h2) throws Exception {
        h2.frame(TYPE_PING, 0, 0, new byte[8]);
        h2.flush();
        for (Frame f = h2.read(); !isPingAck(f, 0); f = h2.read()) {
            if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
            if (f.type() == TYPE_DATA) fail("a DATA frame of " + f.payload().length + " bytes on a window under 1 KiB");
        }
    }

    /**
     * h2spec 6.9.2/2: a window made negative by a lower SETTINGS_INITIAL_WINDOW_SIZE (3, then 2),
     * then opened by a WINDOW_UPDATE of 2, lets one byte through, which the server sends.
     */
    @Test
    void aNegativeWindowReopenedSendsWhatItAllows() throws Exception {
        int port = start(_ -> Response.ok(Body.of(new byte[16])));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 3))) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals(3, awaitFrame(h2, TYPE_DATA, 1, -1).payload().length);
            h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_INITIAL_WINDOW_SIZE, 2));
            h2.frame(TYPE_WINDOW_UPDATE, 0, 1, increment(2));
            h2.flush();
            assertEquals(1, awaitFrame(h2, TYPE_DATA, 1, -1).payload().length);
        }
    }

    /**
     * A window of one byte (h2spec 6.9.1/1), opened one byte at a time on the stream and the
     * connection, serves the response one byte per frame: each DATA frame costs the client a
     * WINDOW_UPDATE, and none counts against the budget. Before the fix, a WINDOW_UPDATE of less
     * than 1 KiB counted, and the connection ended after about 1,000 bytes.
     */
    @Test
    void aWindowOfOneByteOpenedAByteAtATimeIsServed() throws Exception {
        int size = 2_000;
        int port = start(_ -> Response.ok(Body.of(new byte[size])));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 1))) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals(size, readCrediting(h2, 1, 1));
        }
    }

    /**
     * A reader that, once its window is full, credits each read as it makes it (Go's x/net/http2
     * sends a WINDOW_UPDATE whenever the credit at least doubles the peer's window): 10 bytes at a
     * time, on the stream and the connection. Before the fix, those WINDOW_UPDATEs of less than 1 KiB
     * counted, and the connection ended.
     */
    @Test
    void aReaderCreditingEachSmallReadIsServed() throws Exception {
        int size = 64 * 1024;
        int port = start(_ -> Response.ok(Body.of(new byte[size])));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 16 * 1024))) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals(size, readCrediting(h2, 1, 10));
        }
    }

    /**
     * A small window (h2load {@code -w 10}: 1,023 bytes) credited as nghttp2 does, once half of it
     * is consumed, while the handler writes messages of 300 then 900 bytes. A floor of the whole
     * initial window would leave the 900-byte message waiting for 900 bytes of window the client
     * never opens, as it holds back the 300 bytes it consumed.
     */
    @Test
    void aSmallWindowCreditedAtHalfIsServedWhateverTheWriteSizes() throws Exception {
        int pairs = 50;
        startGrpc(call -> {
            for (int i = 0; i < pairs; i++) {
                call.send(new byte[300]);
                call.send(new byte[900]);
            }
        });
        try (var h2 = H2TestConnection.open(server.port(), setting(SETTINGS_INITIAL_WINDOW_SIZE, 1_023))) {
            h2.headers(1, true, grpcRequest());
            h2.flush();
            assertEquals(pairs * (305 + 905), readCrediting(h2, 1_023 / 2, 0));
        }
    }

    /**
     * A slow reader with a small window: 4 KiB, opened 2 KiB at a time, stream and connection, for a
     * 256 KiB response, is served whole.
     */
    @Test
    void aReaderWithASmallWindowIsServed() throws Exception {
        int size = 256 * 1024;
        int port = start(_ -> Response.ok(Body.of(new byte[size])));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 4_096))) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals(size, readCrediting(h2, 2_048, 0));
        }
    }

    // --- legitimate traffic --------------------------------------------------------------------

    /**
     * DATA the server sent earlier pays for nothing later: after a 15,000-message server stream, a
     * flood of 12,000 PINGs ends the connection. Before the fix each DATA frame sent added a token
     * for good, and the 12,000 were all answered.
     */
    @Test
    void dataReceivedEarlierDoesNotPayForAFloodOfPingsLater() throws Exception {
        int messages = 15_000;
        startGrpc(call -> {
            for (int i = 0; i < messages; i++) call.send(new byte[] {1, 2, 3, 4});
        });
        try (var h2 = H2TestConnection.open(server.port(), setting(SETTINGS_INITIAL_WINDOW_SIZE, 1 << 30))) {
            h2.frame(
                    TYPE_WINDOW_UPDATE,
                    0,
                    0,
                    ByteBuffer.allocate(4).putInt(1 << 20).array());
            h2.headers(1, true, grpcRequest());
            h2.flush();
            int dataFrames = 0;
            for (Frame f = h2.read(); !(f.type() == TYPE_HEADERS && f.endStream()); f = h2.read()) {
                if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
                if (f.type() == TYPE_DATA) dataFrames++;
            }
            assertTrue(dataFrames >= messages, dataFrames + " DATA frames");
            assertFloodEndsTheConnection(h2, () -> h2.frame(TYPE_PING, 0, 0, new byte[8]), 12);
        }
    }

    /**
     * A gRPC client measures the bandwidth-delay product with a PING each time it receives DATA and
     * has no PING outstanding (gRPC BDP estimation): on a fast link, a PING per round trip. Here a
     * client sends 3,000 messages one after the other on a bidi stream, and pings after each echo it
     * receives: more PINGs than a budget of time alone allows in the seconds it takes. A PING is free
     * when the server sent DATA since it answered the previous one, as gRPC's own servers allow it.
     */
    @Test
    void aBdpPingAfterEveryMessageReceivedIsNotCut() throws Exception {
        int messages = 3_000;
        startGrpc(call -> {
            for (byte[] m = call.receive(); m != null; m = call.receive()) call.send(m);
        });
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.frame(TYPE_HEADERS, FLAG_END_HEADERS, 1, grpcRequest());
            for (long i = 0; i < messages; i++) {
                h2.data(1, false, new byte[] {0, 0, 0, 0, 4, 1, 2, 3, 4});
                h2.flush();
                awaitFrame(h2, TYPE_DATA, 1, -1);
                h2.frame(TYPE_PING, 0, 0, ByteBuffer.allocate(8).putLong(i).array());
                h2.flush();
                awaitFrame(h2, TYPE_PING, 0, i);
            }
            h2.data(1, true, new byte[0]);
            h2.flush();
            Frame trailers = awaitFrame(h2, TYPE_HEADERS, 1, -1);
            while (!trailers.endStream()) trailers = awaitFrame(h2, TYPE_HEADERS, 1, -1);
            assertEquals("0", trailers.headers().get("grpc-status"));
        }
    }

    /** A burst of 500 PINGs (a client probing its connection pool, say) is answered in full. */
    @Test
    void aBurstOfPingsIsAnswered() throws Exception {
        int port = start(this::holdOrCount);
        try (var h2 = H2TestConnection.open(port)) {
            for (int i = 0; i < 500; i++)
                h2.frame(TYPE_PING, 0, 0, ByteBuffer.allocate(8).putLong(i).array());
            h2.flush();
            assertPingAnswered(h2, 499);
        }
    }

    /** A body sent in 5,000 DATA frames of one byte each is served: small DATA frames carry bytes, and flow control bounds them. */
    @Test
    void aBodyInManySmallDataFramesIsServed() throws Exception {
        int port = start(this::holdOrCount);
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, false, requestHeaders("POST", "/count"));
            for (int i = 0; i < 5_000; i++) h2.data(1, false, new byte[] {7});
            h2.data(1, true, new byte[0]);
            h2.flush();
            assertEquals("5000", h2.reply(1).body());
        }
    }

    // --- helpers -------------------------------------------------------------------------------

    private static int streamId(int index) {
        return 2 * index + 1;
    }

    private static byte[] increment(int bytes) {
        return ByteBuffer.allocate(4).putInt(bytes).array();
    }

    private static boolean isPingAck(Frame f, long payload) {
        return f.type() == TYPE_PING
                && (f.flags() & FLAG_ACK) != 0
                && ByteBuffer.wrap(f.payload()).getLong() == payload;
    }

    /**
     * Reads stream 1 to its end as a client that credits what it receives: whenever at least
     * {@code threshold} bytes are uncredited, it opens the stream and the connection windows by
     * {@code unit} bytes at a time ({@code 0}: all of them at once). A GOAWAY or a reset fails.
     *
     * @return the DATA bytes received
     */
    private static int readCrediting(H2TestConnection h2, int threshold, int unit) throws IOException {
        int received = 0;
        int uncredited = 0;
        for (Frame f = h2.read(); !(f.streamId() == 1 && f.endStream() && f.type() != TYPE_DATA); f = h2.read()) {
            if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ") after " + received);
            if (f.type() == TYPE_RST_STREAM) fail("RST_STREAM (error " + f.errorCode() + ") after " + received);
            if (f.type() != TYPE_DATA || f.streamId() != 1) continue;
            received += f.payload().length;
            if (f.endStream()) return received;
            uncredited += f.payload().length;
            while (uncredited >= threshold && uncredited > 0) {
                int credit = unit == 0 ? uncredited : Math.min(unit, uncredited);
                h2.frame(TYPE_WINDOW_UPDATE, 0, 1, increment(credit));
                h2.frame(TYPE_WINDOW_UPDATE, 0, 0, increment(credit));
                uncredited -= credit;
            }
            h2.flush();
        }
        return received;
    }

    /**
     * Sends {@code frame} {@link #BATCHES} x {@link #BATCH} times while another thread reads what the
     * server sends, and requires the server to end the connection. The server closes the connection
     * with frames of the flood still unread, so its TCP reset may discard the GOAWAY before the
     * client reads it: the error code of the GOAWAY is checked whenever it arrives.
     */
    private static void assertFloodEndsTheConnection(H2TestConnection h2, Frames frame) throws Exception {
        assertFloodEndsTheConnection(h2, frame, BATCHES);
    }

    /** {@link #assertFloodEndsTheConnection(H2TestConnection, Frames)} with {@code batches} of {@link #BATCH} frames. */
    private static void assertFloodEndsTheConnection(H2TestConnection h2, Frames frame, int batches) throws Exception {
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
        try {
            for (int batch = 0; batch < batches && ended.getCount() > 0; batch++) {
                for (int i = 0; i < BATCH; i++) frame.write();
                h2.flush();
            }
        } catch (IOException _) {
            // broken pipe: the server closed the connection under the flood
        }
        boolean closed = ended.await(5, TimeUnit.SECONDS);
        stop.set(true);
        reader.join();
        assertTrue(closed, batches * BATCH + " frames, and the connection lives on");
        if (goaway.get() != null) assertEquals(ENHANCE_YOUR_CALM, goaway.get().goawayErrorCode());
    }

    /** Reads up to the ACK of the PING whose payload is {@code last}; a GOAWAY fails. */
    private static void assertPingAnswered(H2TestConnection h2, long last) throws IOException {
        awaitFrame(h2, TYPE_PING, 0, last);
    }

    /**
     * Reads up to the next frame of {@code type} on {@code streamId}; for a PING, the ACK whose
     * payload is {@code ping}. A GOAWAY, or a reset of the stream, fails.
     */
    private static Frame awaitFrame(H2TestConnection h2, int type, int streamId, long ping) throws IOException {
        while (true) {
            Frame f = h2.read();
            if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
            if (f.type() == TYPE_RST_STREAM && f.streamId() == streamId)
                fail("stream " + streamId + " reset (error " + f.errorCode() + ")");
            if (f.type() != type || f.streamId() != streamId) continue;
            if (type != TYPE_PING) return f;
            if ((f.flags() & FLAG_ACK) != 0 && ByteBuffer.wrap(f.payload()).getLong() == ping) return f;
        }
    }
}
