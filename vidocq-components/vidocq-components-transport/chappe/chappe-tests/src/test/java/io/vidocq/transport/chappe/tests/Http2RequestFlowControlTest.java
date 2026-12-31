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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcRoutes;
import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.grpc.internal.GrpcFrameWriter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * CHAPPE-024: the HTTP/2 stream window reopens as the handler reads the body, so a stream buffers at
 * most its window; a client overrunning it gets a stream FLOW_CONTROL_ERROR; readTimeout bounds the
 * wait for the next DATA frame, except on a call routed to a gRPC handler ({@code Router.grpc}),
 * whatever the content-type a client sends to a plain handler. The padded upload is guarded by {@link
 * Http2PaddedDataFlowControlTest} (CHAPPE-023).
 *
 * <p>The scenarios were written for windows of 65,535 bytes for a stream and 262,140 for a connection, the values
 * before the windows were configurable: the server here is set to them, and {@link Http2ReceiveWindowsTest} covers
 * the defaults and other values.
 */
class Http2RequestFlowControlTest {

    private static final String GRPC_PATH = "/svc.Upload/Collect";
    private static final String GRPC_WEB_PATH = "/svc.Upload/CollectWeb";
    private static final int INTERNAL_ERROR = 0x2;
    private static final int STREAM_WINDOW = 65_535;
    private static final int CONNECTION_WINDOW = 4 * STREAM_WINDOW;

    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch readSome = new CountDownLatch(1);
    private final CountDownLatch go = new CountDownLatch(1);
    private final CountDownLatch trickled = new CountDownLatch(1);
    private final Router grpcRouter = Router.builder()
            .add(GrpcRoutes.grpc(GRPC_PATH, this::collect))
            .add(GrpcRoutes.grpcWeb(GRPC_WEB_PATH, this::collect))
            .build();
    private Server server;

    @AfterEach
    void tearDown() {
        release.countDown();
        if (server != null) server.stop();
    }

    private void start(Duration readTimeout) {
        server = Server.builder()
                .port(0)
                .readTimeout(readTimeout)
                .http2StreamWindow(STREAM_WINDOW)
                .http2ConnectionWindow(CONNECTION_WINDOW)
                .handler(request -> GRPC_PATH.equals(request.path()) || GRPC_WEB_PATH.equals(request.path())
                        ? grpcRouter.handle(request)
                        : handle(request))
                .build();
        server.start();
    }

    /**
     * {@code /wait-then-read} reads 49,152 bytes once the test releases it; {@code /block} never reads;
     * {@code /read} reads the whole body; a failed read answers {@code failed:<exception>}.
     */
    private Response handle(Request request) throws InterruptedException {
        try {
            return switch (request.path()) {
                case "/wait-then-read" -> {
                    release.await(10, TimeUnit.SECONDS);
                    yield Response.ok("read:" + request.body().asInputStream().readNBytes(49_152).length);
                }
                case "/read-some" -> {
                    int read = request.body().asInputStream().readNBytes(30_000).length;
                    readSome.countDown();
                    release.await(10, TimeUnit.SECONDS);
                    yield Response.ok("read:" + read);
                }
                case "/trickle" -> {
                    go.await(10, TimeUnit.SECONDS);
                    var in = request.body().asInputStream();
                    for (int i = 0; i < 10_000; i++) in.read();
                    trickled.countDown();
                    release.await(10, TimeUnit.SECONDS);
                    yield Response.ok("trickled");
                }
                case "/block" -> {
                    release.await(10, TimeUnit.SECONDS);
                    yield Response.ok("released");
                }
                case "/read" ->
                    Response.ok("read:" + request.body().asInputStream().readAllBytes().length);
                default -> Response.ok("pong");
            };
        } catch (IOException e) {
            return Response.ok("failed:" + e.getClass().getSimpleName());
        }
    }

    /** A client-streaming gRPC call: sums the sizes of the messages it receives up to the half-close. */
    private void collect(GrpcCall call) throws IOException {
        int total = 0;
        byte[] message;
        while ((message = call.receive()) != null) total += message.length;
        call.send(("read:" + total).getBytes(StandardCharsets.US_ASCII));
        call.complete(GrpcStatus.OK, "");
    }

    @Test
    void theStreamWindowReopensOnlyAsTheHandlerReadsTheBody() throws Exception {
        start(Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, false, requestHeaders("POST", "/wait-then-read"));
            for (int i = 0; i < 3; i++) h2.data(1, false, new byte[16_384]);
            h2.flush();
            // The handler has read nothing yet: no WINDOW_UPDATE may reopen stream 1.
            long end = System.nanoTime() + 500_000_000L;
            while (System.nanoTime() < end) {
                Frame f = h2.poll(100);
                if (f != null) {
                    assertFalse(
                            f.type() == TYPE_WINDOW_UPDATE && f.streamId() == 1, "stream 1 credited before any read");
                }
            }
            release.countDown();
            assertTrue(h2.await(TYPE_WINDOW_UPDATE, 1).windowIncrement() >= 32_767);
            assertEquals(new Reply("200", "read:49152"), h2.reply(1));
        }
    }

    @Test
    void aClientOverrunningTheStreamWindowGetsAStreamFlowControlError() throws Exception {
        start(Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, false, requestHeaders("POST", "/block"));
            for (int i = 0; i < 3; i++) h2.data(1, false, new byte[16_384]);
            h2.data(1, false, new byte[16_383]); // the whole 65,535-byte stream window
            h2.flush();
            // The connection window is wider than a stream's: the last byte overruns only the stream window.
            h2.data(1, false, new byte[1]); // one byte past the stream window
            h2.flush();
            assertEquals(FLOW_CONTROL_ERROR, h2.await(TYPE_RST_STREAM, 1).errorCode());
            h2.headers(3, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals(new Reply("200", "pong"), h2.reply(3));
        }
    }

    /**
     * The connection window, like the stream's, reopens as the handler reads: 192 KiB of bodies nobody reads on three
     * streams hold it, and nothing credits it on receipt. Before, each DATA frame gave its room back at once.
     */
    @Test
    void theConnectionWindowIsNotCreditedForABodyNobodyReads() throws Exception {
        start(Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            sendUnreadBodies(h2, 3);
            h2.frame(TYPE_PING, 0, 0, new byte[8]);
            h2.flush();
            // The server handles frames in order: its PING ACK follows any WINDOW_UPDATE the DATA brought.
            for (Frame f = h2.read(); !isPingAck(f); f = h2.read()) {
                assertNotEquals(TYPE_GOAWAY, f.type(), "the connection ended");
                assertFalse(
                        f.type() == TYPE_WINDOW_UPDATE && f.streamId() == 0, "the connection credited unread bytes");
            }
        }
    }

    /** What nobody read goes back to the connection window when the responses end, and a client then sends on. */
    @Test
    void theBytesNobodyReadGoBackWhenTheStreamsEnd() throws Exception {
        start(Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            sendUnreadBodies(h2, 3);
            // Every DATA frame reaches the server before a handler ends: a stream that ends first gives back only
            // what it had received, and the rest is credited later, in another WINDOW_UPDATE (BUG-20261223-08).
            awaitPingAck(h2);
            release.countDown(); // the three handlers answer without having read: their streams end
            Frame credit = h2.await(TYPE_WINDOW_UPDATE, 0);
            assertTrue(credit.windowIncrement() >= 65_535, "credited " + credit.windowIncrement());
        }
    }

    /**
     * Whatever its number of streams, a client holds the connection at its window: the fifth stream of 64 KiB nobody
     * reads overruns the 256 KiB the server opened, and ends the connection. Before, the window was credited on
     * receipt, and 100 streams held 6 MiB.
     */
    @Test
    void unreadBodiesOfManyStreamsStopAtTheConnectionWindow() throws Exception {
        start(Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            // The server opens the connection window to four stream windows once it acknowledged our SETTINGS.
            assertEquals(CONNECTION_WINDOW, h2.connectionWindow());
            assertEquals(STREAM_WINDOW, h2.streamWindow());
            sendUnreadBodies(h2, 4);
            h2.headers(9, false, requestHeaders("POST", "/block"));
            h2.data(9, false, new byte[1]); // the connection window is spent
            h2.flush();
            Frame f = h2.read();
            while (f.type() != TYPE_GOAWAY) f = h2.read();
            assertEquals(FLOW_CONTROL_ERROR, f.goawayErrorCode());
        }
    }

    /**
     * Streams uploading together, read as they arrive, share the connection window and go on: 4 streams of 300,000
     * bytes, a client that sends only what its windows allow, and a handler that reads each body to its end.
     */
    @Test
    void severalStreamsUploadTogetherWithinTheConnectionWindow() throws Exception {
        start(Duration.ofSeconds(30));
        int streams = 4;
        int size = 300_000;
        try (var h2 = H2TestConnection.open(server.port())) {
            int[] streamWindow = new int[streams];
            int[] sent = new int[streams];
            var replies = new java.io.ByteArrayOutputStream[streams];
            int ended = 0;
            int connectionWindow = h2.connectionWindow();
            for (int i = 0; i < streams; i++) {
                streamWindow[i] = 65_535;
                replies[i] = new java.io.ByteArrayOutputStream();
                h2.headers(2 * i + 1, false, requestHeaders("POST", "/read"));
            }
            int unsent = streams;
            while (unsent > 0 || ended < streams) {
                boolean wrote = false;
                for (int i = 0; i < streams; i++) {
                    int n = Math.min(Math.min(16_384, size - sent[i]), Math.min(streamWindow[i], connectionWindow));
                    if (n <= 0) continue;
                    sent[i] += n;
                    streamWindow[i] -= n;
                    connectionWindow -= n;
                    h2.data(2 * i + 1, sent[i] == size, new byte[n]);
                    if (sent[i] == size) unsent--;
                    wrote = true;
                }
                h2.flush();
                if (wrote) continue;
                Frame f = h2.read(); // a SocketTimeoutException here means the upload stalled
                assertNotEquals(TYPE_GOAWAY, f.type(), "GOAWAY");
                assertNotEquals(TYPE_RST_STREAM, f.type(), "RST_STREAM on " + f.streamId());
                if (f.type() == TYPE_WINDOW_UPDATE && f.streamId() == 0) connectionWindow += f.windowIncrement();
                else if (f.type() == TYPE_WINDOW_UPDATE) streamWindow[(f.streamId() - 1) / 2] += f.windowIncrement();
                else if (f.type() == TYPE_DATA) replies[(f.streamId() - 1) / 2].writeBytes(f.payload());
                if (f.type() == TYPE_DATA && f.endStream()) ended++;
            }
            for (int i = 0; i < streams; i++)
                assertEquals("read:" + size, replies[i].toString(StandardCharsets.US_ASCII));
        }
    }

    /**
     * The window is not given back that a reader earned while it was still wide, once other streams took it down: one
     * stream read 30,000 bytes (less than the 32 KiB that makes a WINDOW_UPDATE) and waits; four others then hold the
     * rest of the connection window, 227,000 bytes nobody reads, and nothing else is credited. The 30,000 are owed to
     * the client at once, as the window it holds is spent. Before, no event gave them back, and the stream's client
     * stayed blocked with room in its own stream window.
     */
    @Test
    void aCreditOwedIsSentWhenLaterDataSpendsTheWindow() throws Exception {
        start(Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, false, requestHeaders("POST", "/read-some"));
            h2.data(1, false, new byte[16_384]);
            h2.data(1, false, new byte[13_616]);
            h2.flush();
            assertTrue(readSome.await(10, TimeUnit.SECONDS), "the handler read the 30,000 bytes");
            for (int id = 3; id <= 7; id += 2) sendUnread(h2, id, 65_535);
            sendUnread(h2, 9, 35_535); // 30,000 + 3 x 65,535 + 35,535: the connection window is spent
            h2.flush();
            Frame credit = h2.await(TYPE_WINDOW_UPDATE, 0); // a SocketTimeoutException here: it was never sent
            assertTrue(credit.windowIncrement() >= 30_000, "credited " + credit.windowIncrement());
        }
    }

    /**
     * A reader that takes a byte at a time while the window is low gives it back in steps of at least 1 KiB, not a
     * WINDOW_UPDATE of 13 bytes per byte read: 10,000 bytes read one at a time make a few WINDOW_UPDATEs.
     */
    @Test
    void aReaderOfSingleBytesWhileTheWindowIsLowMakesFewWindowUpdates() throws Exception {
        start(Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, false, requestHeaders("POST", "/trickle"));
            for (int id = 3; id <= 7; id += 2) sendUnread(h2, id, 65_535);
            sendUnread(h2, 9, 45_000);
            sendBody(h2, 1, 10_000); // 10,535 bytes of window left
            h2.frame(TYPE_PING, 0, 0, new byte[8]);
            h2.flush();
            for (Frame f = h2.read(); !isPingAck(f); f = h2.read()) {
                assertNotEquals(TYPE_GOAWAY, f.type(), "the connection ended");
            }
            go.countDown();
            assertTrue(trickled.await(30, TimeUnit.SECONDS), "the handler read its 10,000 bytes");
            h2.frame(TYPE_PING, 0, 0, new byte[8]);
            h2.flush();
            int updates = 0;
            for (Frame f = h2.read(); !isPingAck(f); f = h2.read()) {
                assertNotEquals(TYPE_GOAWAY, f.type(), "the connection ended");
                if (f.type() == TYPE_WINDOW_UPDATE && f.streamId() == 0) updates++;
            }
            assertTrue(updates <= 20, updates + " WINDOW_UPDATEs for 10,000 bytes read one at a time");
        }
    }

    /** A connection that ends writes nothing more: the unread bodies its streams drop give nothing back to a peer that is gone. */
    @Test
    void noWindowUpdateFollowsTheGoawayOfAnEndedConnection() throws Exception {
        start(Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            sendUnreadBodies(h2, 1); // 64 KiB of body nobody reads
            h2.frame(TYPE_PING, 0, 0, new byte[8]);
            h2.flush();
            for (Frame f = h2.read(); !isPingAck(f); f = h2.read()) {
                assertNotEquals(TYPE_GOAWAY, f.type(), "the connection ended");
            }
            h2.frame(TYPE_SETTINGS, 0, 1, new byte[0]); // a connection error: PROTOCOL_ERROR
            h2.flush();
            Frame f = h2.read();
            while (f.type() != TYPE_GOAWAY) f = h2.read();
            try {
                for (f = h2.poll(1_000); f != null; f = h2.poll(1_000)) {
                    assertNotEquals(TYPE_WINDOW_UPDATE, f.type(), "a WINDOW_UPDATE after the GOAWAY");
                }
            } catch (IOException _) {
                // the server closed the connection after its GOAWAY: nothing more was written
            }
        }
    }

    /** {@code bytes} of request body on {@code id} that nobody reads, in frames of at most 16,384 bytes (not flushed). */
    private static void sendBody(H2TestConnection h2, int id, int bytes) throws IOException {
        for (int left = bytes; left > 0; left -= 16_384) h2.data(id, false, new byte[Math.min(left, 16_384)]);
    }

    /** A POST /block on {@code id} with {@code bytes} of body nobody reads (not flushed). */
    private static void sendUnread(H2TestConnection h2, int id, int bytes) throws IOException {
        h2.headers(id, false, requestHeaders("POST", "/block"));
        sendBody(h2, id, bytes);
    }

    /** {@code streams} POST /block requests on odd stream ids, each with a whole stream window of body, unread. */
    private static void sendUnreadBodies(H2TestConnection h2, int streams) throws IOException {
        for (int i = 0; i < streams; i++) {
            int id = 2 * i + 1;
            h2.headers(id, false, requestHeaders("POST", "/block"));
            for (int frame = 0; frame < 3; frame++) h2.data(id, false, new byte[16_384]);
            h2.data(id, false, new byte[16_383]); // 65,535 in all
        }
        h2.flush();
    }

    /** Sends a PING and reads up to its ACK: the server handles frames in order, so it has handled all sent before. */
    private static void awaitPingAck(H2TestConnection h2) throws IOException {
        h2.frame(TYPE_PING, 0, 0, new byte[8]);
        h2.flush();
        for (Frame f = h2.read(); !isPingAck(f); f = h2.read()) {
            assertNotEquals(TYPE_GOAWAY, f.type(), "the connection ended");
        }
    }

    private static boolean isPingAck(Frame f) {
        return f.type() == TYPE_PING && (f.flags() & FLAG_ACK) != 0;
    }

    @Test
    void aStalledHttp2BodyFailsTheReadAfterTheReadTimeout() throws Exception {
        start(Duration.ofMillis(300));
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, false, requestHeaders("POST", "/read"));
            h2.data(1, false, "abc".getBytes(StandardCharsets.US_ASCII));
            h2.flush(); // and nothing more: the body stalls
            assertEquals(new Reply("200", "failed:SocketTimeoutException"), h2.reply(1));
        }
    }

    @Test
    void anIdleCallRoutedToAGrpcHandlerIsExemptFromTheReadTimeout() throws Exception {
        start(Duration.ofMillis(300));
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(
                    1, false, requestHeaders("POST", GRPC_PATH, "content-type", "application/grpc", "te", "trailers"));
            h2.data(1, false, GrpcFrameWriter.encode("abc".getBytes(StandardCharsets.US_ASCII)));
            h2.flush();
            // A client-streaming call pauses three times longer than readTimeout: a timed-out read
            // would end the call within this wait.
            assertNull(h2.poll(900), "the idle gRPC call was answered before its half-close");
            h2.data(1, true, GrpcFrameWriter.encode("def".getBytes(StandardCharsets.US_ASCII)));
            h2.flush();
            Reply reply = h2.reply(1);
            assertEquals("200", reply.status());
            assertTrue(reply.body().endsWith("read:6"), reply.body());
        }
    }

    @Test
    void aGrpcContentTypeDoesNotExemptAPlainHandlerFromTheReadTimeout() throws Exception {
        start(Duration.ofMillis(300));
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, false, requestHeaders("POST", "/read", "content-type", "application/grpc+proto"));
            h2.data(1, false, "abc".getBytes(StandardCharsets.US_ASCII));
            h2.flush(); // and nothing more: the body stalls
            assertEquals(new Reply("200", "failed:SocketTimeoutException"), h2.reply(1));
        }
    }

    /** A gRPC-Web call in text mode reads its whole body at once: readTimeout bounds it, as a plain body. */
    @Test
    void aStalledGrpcWebTextBodyIsResetAfterTheReadTimeout() throws Exception {
        start(Duration.ofMillis(300));
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, false, requestHeaders("POST", GRPC_WEB_PATH, "content-type", "application/grpc-web-text"));
            h2.data(1, false, "AAAA".getBytes(StandardCharsets.US_ASCII));
            h2.flush(); // and nothing more: the body stalls
            assertEquals(INTERNAL_ERROR, h2.await(TYPE_RST_STREAM, 1).errorCode());
        }
    }
}
