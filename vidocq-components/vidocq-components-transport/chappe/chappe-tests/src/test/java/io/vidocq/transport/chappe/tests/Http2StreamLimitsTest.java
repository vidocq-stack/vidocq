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

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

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
 * The resources a peer holds through its streams (BUG-20261203-19): frames on a stream whose request
 * ended, a send window the peer never opens, and streams the peer resets, or makes the server reset,
 * while their handlers still run (Rapid Reset, CVE-2023-44487; MadeYouReset, CVE-2025-8671). Each
 * read is bounded by the 5 s socket timeout of {@link H2TestConnection}: a server that never answers
 * fails the test.
 */
@Timeout(60)
class Http2StreamLimitsTest {

    private static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;

    /** The SETTINGS_MAX_CONCURRENT_STREAMS the server advertises. */
    private static final int MAX_CONCURRENT_STREAMS = 100;

    private static final Duration WRITE_TIMEOUT = Duration.ofMillis(500);

    private Server server;
    private final CountDownLatch hold = new CountDownLatch(1);
    private final AtomicInteger running = new AtomicInteger();
    private final AtomicInteger maxRunning = new AtomicInteger();

    @AfterEach
    void tearDown() {
        hold.countDown();
        if (server != null) server.stop();
    }

    private int start(Handler handler) {
        return start(handler, Duration.ofSeconds(30));
    }

    /** Serves {@code handler} as a gRPC route ({@code grpcWeb}: as a gRPC-Web one) on {@code /svc/M}. */
    private int startGrpc(GrpcHandler handler, boolean grpcWeb, Duration writeTimeout) {
        var router = grpcWeb
                ? Router.builder().add(GrpcRoutes.grpcWeb("/svc/M", handler)).build()
                : Router.builder().add(GrpcRoutes.grpc("/svc/M", handler)).build();
        return start(router, writeTimeout);
    }

    private static byte[] grpcRequest(String contentType, String... extra) {
        String[] fields = new String[4 + extra.length];
        fields[0] = "content-type";
        fields[1] = contentType;
        fields[2] = "te";
        fields[3] = "trailers";
        System.arraycopy(extra, 0, fields, 4, extra.length);
        return requestHeaders("POST", "/svc/M", fields);
    }

    private int start(Handler handler, Duration writeTimeout) {
        server = Server.builder()
                .port(0)
                .writeTimeout(writeTimeout)
                .handler(handler)
                .build();
        server.start();
        return server.port();
    }

    /** {@code /hold} counts itself among the running handlers and waits for {@link #hold}; any other path echoes {@code x-echo}. */
    private Response holdingOrEcho(io.vidocq.transport.chappe.api.Request request) throws InterruptedException {
        if (!"/hold".equals(request.path())) {
            String echo = request.headers().firstOrNull("x-echo");
            return Response.ok(echo == null ? "ok" : echo);
        }
        int now = running.incrementAndGet();
        maxRunning.accumulateAndGet(now, Math::max);
        try {
            hold.await(30, TimeUnit.SECONDS);
            return Response.ok("held");
        } finally {
            running.decrementAndGet();
        }
    }

    // --- A: frames on a stream whose request ended -------------------------------------------------

    /**
     * A second HEADERS with END_STREAM on a stream whose request already ended is a stream error
     * STREAM_CLOSED (RFC 9113 §5.1, half-closed (remote)). Before the fix it was taken as trailers
     * again, and each one added an entry to the stream's unbounded body queue while the handler ran:
     * a heap exhaustion with 9-byte frames. Its block is still decoded, for the HPACK context.
     */
    @Test
    void trailersOnAStreamWhoseRequestEndedResetItWithStreamClosed() throws IOException {
        int port = start(this::holdingOrEcho);
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, true, requestHeaders("GET", "/hold"));
            // inserts x-echo: indexed into the dynamic table, which stream 3 refers to
            h2.headers(1, true, literalWithIndexing("x-echo", "still-in-sync"));
            h2.flush();

            Frame reset = h2.await(TYPE_RST_STREAM, 1);
            assertEquals(STREAM_CLOSED, reset.errorCode());

            h2.headers(3, true, concat(requestHeaders("GET", "/echo"), indexed(62)));
            h2.flush();
            Reply reply = h2.reply(3);
            assertEquals("200", reply.status());
            assertEquals("still-in-sync", reply.body());
        }
    }

    /** The same after a body that ended with its last DATA frame. */
    @Test
    void trailersAfterABodyThatEndedResetTheStream() throws IOException {
        int port = start(this::holdingOrEcho);
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, false, requestHeaders("POST", "/hold"));
            h2.data(1, true, new byte[] {1, 2, 3});
            h2.headers(1, true, literalWithoutIndexing("grpc-status", "0"));
            h2.flush();

            Frame reset = h2.await(TYPE_RST_STREAM, 1);
            assertEquals(STREAM_CLOSED, reset.errorCode());
        }
    }

    /** Trailers that end a request still under way are accepted, once. */
    @Test
    void trailersThatEndTheRequestAreServed() throws IOException {
        int port = start(request -> {
            byte[] body = request.body().asInputStream().readAllBytes();
            return Response.ok(body.length + ":" + request.trailers().firstOrNull("x-checksum"));
        });
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, false, requestHeaders("POST", "/"));
            h2.data(1, false, new byte[] {1, 2, 3});
            h2.headers(1, true, literalWithoutIndexing("x-checksum", "abc"));
            h2.flush();

            Reply reply = h2.reply(1);
            assertEquals("200", reply.status());
            assertEquals("3:abc", reply.body());
        }
    }

    // --- B: a send window the peer never opens -----------------------------------------------------

    /**
     * A client that sets SETTINGS_INITIAL_WINDOW_SIZE to 0 and never sends a WINDOW_UPDATE: the
     * response thread waits for the stream window no longer than {@code writeTimeout}, then the stream
     * is reset with CANCEL and the response body released. Before the fix the thread waited forever,
     * holding the body.
     */
    @Test
    void aStreamWindowThatNeverOpensResetsTheStreamAfterWriteTimeout() throws Exception {
        var released = new CountDownLatch(1);
        int port = start(_ -> Response.ok(trackedBody(new byte[1_000], released)), WRITE_TIMEOUT);
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 0))) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();

            Frame reset = h2.await(TYPE_RST_STREAM, 1);
            assertEquals(CANCEL, reset.errorCode());
            assertTrue(released.await(5, TimeUnit.SECONDS), "the response body was never released");

            // the connection serves on
            h2.frame(TYPE_SETTINGS, 0, 0, setting(SETTINGS_INITIAL_WINDOW_SIZE, 65_535));
            h2.headers(3, true, requestHeaders("GET", "/small"));
            h2.flush();
            assertEquals(1_000, h2.reply(3).body().length());
        }
    }

    /**
     * A client that never credits the connection window: once the 65,535 bytes of the initial window
     * are sent, every response waits on it. After {@code writeTimeout} the connection ends with
     * GOAWAY(ENHANCE_YOUR_CALM), then is closed. Before the fix the response thread waited forever.
     */
    @Test
    void aConnectionWindowThatNeverOpensEndsTheConnectionAfterWriteTimeout() throws Exception {
        var released = new CountDownLatch(1);
        int port = start(_ -> Response.ok(trackedBody(new byte[200_000], released)), WRITE_TIMEOUT);
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 1 << 30))) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();

            int received = 0;
            Frame goaway = null;
            while (goaway == null) {
                Frame f = h2.read();
                if (f.type() == TYPE_DATA) received += f.payload().length;
                if (f.type() == TYPE_GOAWAY) goaway = f;
            }
            assertEquals(65_535, received);
            assertEquals(ENHANCE_YOUR_CALM, goaway.goawayErrorCode());
            assertClosed(h2);
            assertTrue(released.await(5, TimeUnit.SECONDS), "the response body was never released");
        }
    }

    /**
     * A client that opens its window a little at a time, 1 KiB each time well within {@code writeTimeout},
     * makes progress: its response is never cut, however long it takes in all. The stream must send 1 KiB
     * per {@code writeTimeout} it waits (BUG-20261210-82): this client used to open 500 bytes at a time,
     * which needs three openings within {@code writeTimeout} at the pace of the test.
     */
    @Test
    void aWindowThatOpensSlowlyButSteadilyIsNotCut() throws Exception {
        int port = start(_ -> Response.ok(Body.of(new byte[16_000])), WRITE_TIMEOUT);
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 0))) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();

            try (var _ = new SlowCredits(h2, 1, 1_024)) {
                long started = System.nanoTime();
                Reply reply = h2.reply(1);
                assertEquals(16_000, reply.body().length());
                assertTrue(
                        System.nanoTime() - started > 3 * WRITE_TIMEOUT.toNanos(),
                        "the response should take several write timeouts in all");
            }
        }
    }

    /**
     * A streamed response with gaps longer than {@code writeTimeout} and an open window (Server-Sent
     * Events, a gRPC server stream) waits for nothing: it is never cut.
     */
    @Test
    void aStreamWithLongGapsAndAnOpenWindowIsNotCut() throws Exception {
        int port =
                start(_ -> Response.ok(Body.streaming(new GappedStream(3, Duration.ofMillis(1_200)))), WRITE_TIMEOUT);
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();

            Reply reply = h2.reply(1);
            assertEquals("event\nevent\nevent\n", reply.body());
        }
    }

    /**
     * Ten responses share a connection window the client opens 1 KiB every 150 ms, well within
     * {@code writeTimeout} (500 ms): each opening serves one of them, so a given response may wait
     * far longer than 500 ms for its turn, while the connection as a whole progresses. None is cut.
     * Before the fix each waiter timed its own wait, and the first to starve 500 ms ended the whole
     * connection with GOAWAY. The connection progresses with 1 KiB credited per {@code writeTimeout}
     * (BUG-20261210-82): this client used to open 100 bytes at a time.
     */
    @Test
    void aConnectionWindowSharedByManyStreamsIsNotCutWhileItProgresses() throws Exception {
        int port = start(
                request -> Response.ok(Body.of(new byte["/big".equals(request.path()) ? 65_535 : 3_000])),
                WRITE_TIMEOUT);
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, true, requestHeaders("GET", "/big")); // takes the whole connection window
            h2.flush();
            assertEquals(65_535, h2.reply(1).body().length());

            int streams = 10;
            for (int i = 0; i < streams; i++) h2.headers(3 + 2 * i, true, requestHeaders("GET", "/small"));
            h2.flush();

            try (var _ = new SlowCredits(h2, 0, 1_024)) {
                int ended = 0;
                int received = 0;
                while (ended < streams) {
                    Frame f = h2.read();
                    if (f.type() == TYPE_GOAWAY)
                        fail("GOAWAY (error " + f.goawayErrorCode() + ") after " + received + " bytes");
                    if (f.type() == TYPE_RST_STREAM)
                        fail("stream " + f.streamId() + " reset (error " + f.errorCode() + ")");
                    if (f.type() == TYPE_DATA) received += f.payload().length;
                    if (f.streamId() != 0 && f.endStream()) ended++;
                }
                assertEquals(streams * 3_000, received);
            }
        }
    }

    // --- B2: nothing is sent on a stream once it was reset -----------------------------------------

    /**
     * A gRPC call whose stream window stays closed: the stream is reset with CANCEL, and nothing
     * follows on it. Before the fix the call runner then completed the call with INTERNAL, and its
     * trailers went out on the stream just reset (RFC 9113 §5.1).
     */
    @Test
    void aGrpcCallResetForAStalledWindowSendsNoTrailers() throws Exception {
        int port = startGrpc(call -> call.send(new byte[100]), false, WRITE_TIMEOUT);
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 0))) {
            h2.headers(1, true, grpcRequest("application/grpc"));
            h2.flush();

            Frame reset = h2.await(TYPE_RST_STREAM, 1);
            assertEquals(CANCEL, reset.errorCode());
            assertNothingMoreOn(h2, 1);
        }
    }

    /**
     * A gRPC (or gRPC-Web) call the client resets while its handler runs: the handler's completion
     * sends nothing. Before the fix the call runner wrote its response headers after the client's
     * RST_STREAM.
     */
    @Test
    void aGrpcCallThePeerResetSendsNothing() throws Exception {
        assertPeerResetCallSendsNothing(false, "application/grpc");
    }

    @Test
    void aGrpcWebCallThePeerResetSendsNothing() throws Exception {
        assertPeerResetCallSendsNothing(true, "application/grpc-web");
    }

    private void assertPeerResetCallSendsNothing(boolean grpcWeb, String contentType) throws Exception {
        var entered = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        int port = startGrpc(
                _ -> {
                    entered.countDown();
                    try {
                        hold.await(10, TimeUnit.SECONDS);
                    } finally {
                        finished.countDown();
                    }
                },
                grpcWeb,
                Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(port)) {
            h2.headers(1, true, grpcRequest(contentType));
            h2.flush();
            assertTrue(entered.await(5, TimeUnit.SECONDS), "the handler never ran");

            h2.frame(
                    TYPE_RST_STREAM, 0, 1, ByteBuffer.allocate(4).putInt(CANCEL).array());
            h2.flush();
            pingRoundTrip(h2); // the server has handled the reset when it answers the PING behind it
            hold.countDown();
            assertTrue(finished.await(5, TimeUnit.SECONDS), "the handler never returned");

            assertNothingMoreOn(h2, 1);
        }
    }

    /**
     * A gRPC deadline that expires while the response waits for a connection window the client
     * never opens: the call ends with DEADLINE_EXCEEDED at its deadline (300 ms), not at
     * {@code writeTimeout} (20 s). Before the fix the cancel did not wake the sender parked on the
     * connection window, and the deadline's trailers waited behind it.
     */
    @Test
    void aGrpcDeadlineEndsACallParkedOnTheConnectionWindow() throws Exception {
        int port = startGrpc(call -> call.send(new byte[200_000]), false, Duration.ofSeconds(20));
        try (var h2 = H2TestConnection.open(port, setting(SETTINGS_INITIAL_WINDOW_SIZE, 1 << 30))) {
            h2.headers(1, true, grpcRequest("application/grpc", "grpc-timeout", "300m"));
            h2.flush();

            String grpcStatus = null;
            while (grpcStatus == null) {
                Frame f = h2.read(); // 5 s at most each
                if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ")");
                if (f.type() == TYPE_RST_STREAM && f.streamId() == 1)
                    fail("stream reset (error " + f.errorCode() + ")");
                if (f.type() == TYPE_HEADERS && f.streamId() == 1)
                    grpcStatus = f.headers().get("grpc-status");
            }
            assertEquals("4", grpcStatus, "grpc-status");
        }
    }

    /** No frame on {@code streamId} for a second. */
    private static void assertNothingMoreOn(H2TestConnection h2, int streamId) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < deadline) {
            Frame f = h2.poll(100);
            if (f != null && f.streamId() == streamId) {
                fail("frame type " + f.type() + " sent on stream " + streamId + " after its reset");
            }
        }
    }

    // --- C: Rapid Reset and MadeYouReset -----------------------------------------------------------

    /**
     * Rapid Reset (CVE-2023-44487): HEADERS then RST_STREAM, over and over. The reset frees the
     * stream's place among SETTINGS_MAX_CONCURRENT_STREAMS, but its handler runs on. Before the fix
     * the 300 streams below ran 300 handlers at once, past the 100 the server advertises; a stream
     * past the limit is now refused while the handlers of reset streams still run.
     */
    @Test
    void rapidResetRunsNoMoreHandlersThanMaxConcurrentStreams() throws Exception {
        int port = start(this::holdingOrEcho);
        try (var h2 = H2TestConnection.open(port)) {
            for (int i = 0; i < 3 * MAX_CONCURRENT_STREAMS; i++) {
                int streamId = 2 * i + 1;
                h2.headers(streamId, true, requestHeaders("GET", "/hold"));
                h2.frame(
                        TYPE_RST_STREAM,
                        0,
                        streamId,
                        ByteBuffer.allocate(4).putInt(CANCEL).array());
            }
            h2.flush();

            awaitSteadyRunningCount(h2);
            assertTrue(
                    maxRunning.get() <= MAX_CONCURRENT_STREAMS,
                    maxRunning.get() + " handlers ran at once, past SETTINGS_MAX_CONCURRENT_STREAMS");
            assertServesOnceReleased(h2, 6 * MAX_CONCURRENT_STREAMS + 1);
        }
    }

    /**
     * MadeYouReset (CVE-2025-8671): the client makes the server reset each stream, here with DATA on
     * a stream whose request ended (STREAM_CLOSED). The same bound applies: a stream the server reset
     * keeps its place until its handler ends. Before the fix, 300 handlers ran at once.
     */
    @Test
    void madeYouResetRunsNoMoreHandlersThanMaxConcurrentStreams() throws Exception {
        int port = start(this::holdingOrEcho);
        try (var h2 = H2TestConnection.open(port)) {
            for (int i = 0; i < 3 * MAX_CONCURRENT_STREAMS; i++) {
                int streamId = 2 * i + 1;
                h2.headers(streamId, true, requestHeaders("GET", "/hold"));
                h2.data(streamId, false, new byte[] {0});
            }
            h2.flush();

            awaitSteadyRunningCount(h2);
            assertTrue(
                    maxRunning.get() <= MAX_CONCURRENT_STREAMS,
                    maxRunning.get() + " handlers ran at once, past SETTINGS_MAX_CONCURRENT_STREAMS");
            assertServesOnceReleased(h2, 6 * MAX_CONCURRENT_STREAMS + 1);
        }
    }

    /**
     * A peer that keeps resetting streams whose handlers run, round after round, ends with
     * GOAWAY(ENHANCE_YOUR_CALM), then the server closes the connection: each round costs the server a
     * handler per stream, and the client nothing. Before the fix the connection lived on.
     *
     * <p>The server closes the connection with frames of the flood still unread, so its TCP reset
     * may discard the GOAWAY before the client reads it: the test requires the end of the
     * connection, and checks the error code of the GOAWAY whenever it arrives.</p>
     */
    @Test
    void aSustainedFloodOfResetsEndsTheConnection() throws Exception {
        int port = start(Http2StreamLimitsTest::briefHandler);
        try (var h2 = H2TestConnection.open(port)) {
            var goaway = new java.util.concurrent.atomic.AtomicReference<Frame>();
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
                int streamId = 1;
                for (int round = 0; round < 50 && ended.getCount() > 0; round++) {
                    for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++, streamId += 2) {
                        h2.headers(streamId, true, requestHeaders("GET", "/"));
                        h2.frame(
                                TYPE_RST_STREAM,
                                0,
                                streamId,
                                ByteBuffer.allocate(4).putInt(CANCEL).array());
                    }
                    h2.flush();
                    pause(Duration.ofMillis(60)); // the client paces its rounds: the handlers of the last one end
                }
            } catch (IOException _) {
                // broken pipe: the server closed the connection under the flood
            }
            assertTrue(ended.await(5, TimeUnit.SECONDS), "50 rounds of 100 resets, and the connection lives on");
            stop.set(true);
            reader.join();
            if (goaway.get() != null)
                assertEquals(ENHANCE_YOUR_CALM, goaway.get().goawayErrorCode());
        }
    }

    /**
     * A client that cancels every stream it has open, a few times in a row (a browser leaving a page
     * that loads 100 resources), stays connected.
     */
    @Test
    void aFewRoundsOfCancelledStreamsKeepTheConnection() throws Exception {
        int port = start(Http2StreamLimitsTest::briefHandler);
        try (var h2 = H2TestConnection.open(port)) {
            int streamId = 1;
            for (int round = 0; round < 3; round++) {
                for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++, streamId += 2) {
                    h2.headers(streamId, true, requestHeaders("GET", "/echo"));
                    h2.frame(
                            TYPE_RST_STREAM,
                            0,
                            streamId,
                            ByteBuffer.allocate(4).putInt(CANCEL).array());
                }
                h2.flush();
                assertNull(drainUntilGoaway(h2, 200), "GOAWAY after " + (round + 1) + " rounds of cancels");
            }
            h2.headers(
                    streamId, true, concat(requestHeaders("GET", "/echo"), literalWithoutIndexing("x-echo", "alive")));
            h2.flush();
            assertEquals("alive", h2.reply(streamId).body());
        }
    }

    // --- helpers -----------------------------------------------------------------------------------

    /**
     * A handler that takes 20 ms, then echoes {@code x-echo}: long enough for the RST_STREAM sent right
     * behind its HEADERS to find it still running.
     */
    private static Response briefHandler(io.vidocq.transport.chappe.api.Request request) throws InterruptedException {
        pause(Duration.ofMillis(20)); // the application's work
        String echo = request.headers().firstOrNull("x-echo");
        return Response.ok(echo == null ? "ok" : echo);
    }

    /**
     * Lets {@code duration} pass on purpose. Only for the tests where time passing is the behaviour
     * under test, a slow party rather than a condition to wait for: a client that opens its window in
     * steps or paces its rounds, an application that takes time, a stream with gaps. Every other wait
     * in this class waits on what it needs (a frame, a latch, a PING round trip). Parks rather than
     * sleeps, as {@code StaticFileHandlerIndexTest} does; an early wake-up parks again.
     *
     * @throws InterruptedException if the thread is interrupted, as a sleep would be
     */
    private static void pause(Duration duration) throws InterruptedException {
        long deadline = System.nanoTime() + duration.toNanos();
        for (long left = duration.toNanos(); left > 0; left = deadline - System.nanoTime()) {
            if (Thread.interrupted()) throw new InterruptedException();
            LockSupport.parkNanos(left);
        }
    }

    /**
     * Sends PING and reads up to its ACK: the server handled every frame sent before it. A frame on a
     * stream on the way fails, so nothing the caller checks for afterwards can go unseen.
     */
    private static void pingRoundTrip(H2TestConnection h2) throws IOException {
        h2.frame(TYPE_PING, 0, 0, new byte[8]);
        h2.flush();
        while (true) {
            Frame f = h2.read();
            if (f.streamId() != 0)
                fail("frame type " + f.type() + " on stream " + f.streamId() + " before the PING ACK");
            if (f.type() == TYPE_GOAWAY) fail("GOAWAY (error " + f.goawayErrorCode() + ") before the PING ACK");
            if (f.type() == TYPE_PING && (f.flags() & FLAG_ACK) != 0) return;
        }
    }

    /**
     * A client that opens a window {@code increment} bytes at a time, every 150 ms, until closed:
     * stream {@code streamId}'s, or the connection's for 0.
     */
    private static final class SlowCredits implements AutoCloseable {
        private final AtomicBoolean done = new AtomicBoolean();
        private final Thread thread;

        SlowCredits(H2TestConnection h2, int streamId, int increment) {
            byte[] payload = ByteBuffer.allocate(4).putInt(increment).array();
            thread = Thread.ofVirtual().start(() -> {
                try {
                    while (!done.get()) {
                        pause(Duration.ofMillis(150));
                        h2.frame(TYPE_WINDOW_UPDATE, 0, streamId, payload);
                        h2.flush();
                    }
                } catch (IOException | InterruptedException _) {
                    // the test ended
                }
            });
        }

        @Override
        public void close() throws InterruptedException {
            done.set(true);
            thread.join();
        }
    }

    /** A body of {@code bytes} that counts {@code released} down when the server closes or releases it. */
    private static Body trackedBody(byte[] bytes, CountDownLatch released) {
        var stream = new ByteArrayInputStream(bytes) {
            @Override
            public void close() {
                released.countDown();
            }
        };
        return Body.of(stream, bytes.length);
    }

    /** Reads frames (and drops them) until the count of running handlers stays put for 500 ms. */
    private void awaitSteadyRunningCount(H2TestConnection h2) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        int last = -1;
        long steadySince = System.nanoTime();
        while (System.nanoTime() < deadline) {
            Frame f = h2.poll(50);
            if (f != null && f.type() == TYPE_GOAWAY) {
                fail("GOAWAY (error " + f.goawayErrorCode() + ")");
            }
            int now = running.get();
            if (now != last) {
                last = now;
                steadySince = System.nanoTime();
            } else if (System.nanoTime() - steadySince > TimeUnit.MILLISECONDS.toNanos(500)) {
                return;
            }
        }
    }

    /** Releases the held handlers, waits for them to end, and checks a new stream is served. */
    private void assertServesOnceReleased(H2TestConnection h2, int streamId) throws IOException {
        hold.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (running.get() > 0 && System.nanoTime() < deadline) {
            h2.poll(50);
        }
        assertEquals(0, running.get(), "handlers still running");
        h2.headers(streamId, true, concat(requestHeaders("GET", "/echo"), literalWithoutIndexing("x-echo", "alive")));
        h2.flush();
        assertEquals("alive", h2.reply(streamId).body());
    }

    /** Reads frames for {@code millis}; the GOAWAY among them, or {@code null}. A closed connection fails. */
    private static Frame drainUntilGoaway(H2TestConnection h2, int millis) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < deadline) {
            Frame f = h2.poll(Math.max(1, (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            if (f != null && f.type() == TYPE_GOAWAY) return f;
        }
        return null;
    }

    /** The server closed the connection: the next read ends the stream (or is refused). */
    private static void assertClosed(H2TestConnection h2) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            try {
                h2.poll(500); // frames still on the way are skipped, until the stream ends
            } catch (EOFException | SocketException _) {
                return;
            }
        }
        fail("the connection is still open");
    }

    /** {@code count} lines {@code event}, each after a pause of {@code gap}. */
    private static final class GappedStream extends InputStream {
        private final Duration gap;
        private int left;
        private byte[] chunk = new byte[0];
        private int pos;

        GappedStream(int count, Duration gap) {
            this.left = count;
            this.gap = gap;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (pos == chunk.length) {
                if (left == 0) return -1;
                try {
                    pause(gap); // the application has nothing to send for a while
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                left--;
                chunk = "event\n".getBytes(StandardCharsets.UTF_8);
                pos = 0;
            }
            int n = Math.min(len, chunk.length - pos);
            System.arraycopy(chunk, pos, b, off, n);
            pos += n;
            return n;
        }
    }
}
