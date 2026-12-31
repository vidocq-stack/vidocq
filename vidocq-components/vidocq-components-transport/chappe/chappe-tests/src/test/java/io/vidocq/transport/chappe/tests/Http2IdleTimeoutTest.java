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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.ServerConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@code idleTimeout} bounds an HTTP/2 connection that serves no stream, from its preface on, over
 * h2c and TLS; PING or SETTINGS frames do not keep it open, and a stream being served does, however
 * long it lasts. A frame or a header block once begun must end within {@code readTimeout}. The
 * connection preface must end with SETTINGS, and empty CONTINUATION frames count against the header
 * block cap (BUG-20261203-16, BUG-20261203-23).
 */
class Http2IdleTimeoutTest {

    private static final Duration IDLE = Duration.ofMillis(500);
    private static final Duration LONG = Duration.ofSeconds(30);
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int BIG = 8 * 1024 * 1024;
    private static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;
    private static final int MAX_WINDOW = Integer.MAX_VALUE;
    private static final int DEFAULT_WINDOW = 65_535;

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    /** Released at the end of each test: a handler parked on it holds its stream open. */
    private final CountDownLatch release = new CountDownLatch(1);

    private final CountDownLatch handlerEntered = new CountDownLatch(1);
    private Server server;

    @BeforeAll
    static void tls() throws Exception {
        KeyStore serverKeys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        KeyStore trustServer = TlsFixtures.trustStore(TlsFixtures.certificate(serverKeys, "server"));
        serverContext = TlsFixtures.context(serverKeys, trustServer);
        clientContext = TlsFixtures.context(null, trustServer);
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        if (server != null) server.stop();
    }

    // -------------------------------------------------------------------------
    // No stream served: idleTimeout
    // -------------------------------------------------------------------------

    @Test
    void anIdleConnectionIsClosedWithGoaway() throws Exception {
        start(IDLE, LONG, null);
        try (var h2 = H2TestConnection.open(server.port())) {
            var goaway = awaitClose(h2);
            assertNotNull(goaway, "GOAWAY before the close");
            assertEquals(0, goaway.goawayErrorCode(), "NO_ERROR");
            assertEquals(0, lastStreamId(goaway), "no stream was served");
        }
    }

    @Test
    void aPrefaceThatNeverEndsIsClosed() throws Exception {
        start(IDLE, LONG, null);
        try (var socket = connect()) {
            OutputStream out = socket.getOutputStream();
            out.write(PREFACE, 0, 10); // "PRI * HTTP": routed to HTTP/2, then nothing
            out.flush();
            assertClosed(H2TestConnection.over(socket));
        }
    }

    @Test
    void aPrefaceWithoutSettingsIsClosed() throws Exception {
        start(IDLE, LONG, null);
        try (var socket = connect()) {
            var h2 = H2TestConnection.over(socket);
            h2.preface();
            h2.flush();
            assertClosed(h2);
        }
    }

    @Test
    void pingsDoNotKeepAnIdleConnectionOpen() throws Exception {
        start(IDLE, LONG, null);
        try (var h2 = H2TestConnection.open(server.port())) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean open = true;
            while (open && System.nanoTime() < deadline) {
                open = pingAndPause(h2);
            }
            assertFalse(open, "the server still answers PINGs 5 s after the connection went idle");
        }
    }

    @Test
    void settingsDoNotKeepAnIdleConnectionOpen() throws Exception {
        start(IDLE, LONG, null);
        try (var h2 = H2TestConnection.open(server.port())) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean open = true;
            while (open && System.nanoTime() < deadline) {
                open = settingsAndPause(h2);
            }
            assertFalse(open, "the server still answers SETTINGS 5 s after the connection went idle");
        }
    }

    @Test
    void anIdleTlsConnectionIsClosed() throws Exception {
        start(IDLE, LONG, serverContext);
        var socket = (SSLSocket) clientContext.getSocketFactory().createSocket();
        try (socket) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
            handshakeH2(socket);
            assertClosed(H2TestConnection.over(socket)); // handshake done, no preface
        }
    }

    @Test
    void anIdleTlsConnectionAfterItsPrefaceIsClosed() throws Exception {
        start(IDLE, LONG, serverContext);
        var socket = (SSLSocket) clientContext.getSocketFactory().createSocket();
        try (socket) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
            handshakeH2(socket);
            var h2 = H2TestConnection.over(socket);
            h2.preface();
            h2.frame(H2TestConnection.TYPE_SETTINGS, 0, 0, new byte[0]);
            h2.flush();
            var goaway = awaitClose(h2);
            assertNotNull(goaway, "GOAWAY before the close");
            assertEquals(0, goaway.goawayErrorCode(), "NO_ERROR");
        }
    }

    // -------------------------------------------------------------------------
    // A stream being served holds the connection
    // -------------------------------------------------------------------------

    @Test
    void aStreamServedLongerThanIdleTimeoutIsNotCut() throws Exception {
        start(IDLE, LONG, null);
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, H2TestConnection.requestHeaders("GET", "/park"));
            h2.flush();
            assertTrue(handlerEntered.await(5, TimeUnit.SECONDS), "the handler runs");
            assertNull(h2.poll((int) IDLE.toMillis() * 4), "nothing, not even a GOAWAY, while the stream is served");
            release.countDown();
            assertEquals("parked", h2.reply(1).body());
        }
    }

    @Test
    void theIdleBoundRestartsWhenTheLastStreamEnds() throws Exception {
        start(IDLE, LONG, null);
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, H2TestConnection.requestHeaders("GET", "/"));
            h2.flush();
            assertEquals("ok", h2.reply(1).body());
            var goaway = awaitClose(h2);
            assertNotNull(goaway, "GOAWAY before the close");
            assertEquals(0, goaway.goawayErrorCode(), "NO_ERROR");
            assertEquals(1, lastStreamId(goaway), "stream 1 was served");
        }
    }

    @Test
    void requestsCloserThanIdleTimeoutKeepTheConnection() throws Exception {
        start(Duration.ofSeconds(2), LONG, null);
        try (var h2 = H2TestConnection.open(server.port())) {
            for (int stream = 1; stream <= 7; stream += 2) {
                h2.headers(stream, true, H2TestConnection.requestHeaders("GET", "/"));
                h2.flush();
                assertEquals("ok", h2.reply(stream).body());
                assertNull(h2.poll(500), "the connection stays open between requests");
            }
        }
    }

    // -------------------------------------------------------------------------
    // A frame or a header block once begun: readTimeout
    // -------------------------------------------------------------------------

    @Test
    void aHalfReceivedFrameHeaderIsBoundedWhileAStreamIsServed() throws Exception {
        start(LONG, IDLE, null);
        try (var h2 = H2TestConnection.open(server.port())) {
            parkOneStream(h2);
            h2.rawBytes(new byte[] {0, 0, 8, H2TestConnection.TYPE_PING, 0}); // 5 of the 9 header bytes
            h2.flush();
            assertStalledPeerGoaway(awaitClose(h2), 1);
        }
    }

    @Test
    void aHalfReceivedFramePayloadIsBoundedWhileAStreamIsServed() throws Exception {
        start(LONG, IDLE, null);
        try (var h2 = H2TestConnection.open(server.port())) {
            parkOneStream(h2);
            h2.rawBytes(new byte[] {0, 0, 8, H2TestConnection.TYPE_PING, 0, 0, 0, 0, 0, 1, 2}); // 2 of 8 bytes
            h2.flush();
            assertStalledPeerGoaway(awaitClose(h2), 1);
        }
    }

    /** The GOAWAY names no stream: stream 1 opened its block, and was never served. */
    @Test
    void aHeaderBlockThatNeverEndsIsBounded() throws Exception {
        start(LONG, IDLE, null);
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.frame(
                    H2TestConnection.TYPE_HEADERS,
                    H2TestConnection.FLAG_END_STREAM, // no END_HEADERS: CONTINUATION must follow
                    1,
                    H2TestConnection.requestHeaders("GET", "/"));
            h2.flush();
            assertStalledPeerGoaway(awaitClose(h2), 0);
        }
    }

    /**
     * The frame bound times the peer, not the server: a PING that arrives in two segments arms it,
     * then waits for the frame writer to send its ACK while a response to a client that reads
     * nothing for a while holds the writer, longer than {@code readTimeout} but within
     * {@code writeTimeout}. The download must end whole (review of BUG-20261203-23).
     */
    @Test
    void aSplitFrameWaitingForTheFrameWriterIsNotCut() throws Exception {
        start(LONG, IDLE, Duration.ofSeconds(20), null);
        try (var socket = new Socket()) {
            socket.setReceiveBufferSize(2048);
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
            socket.setSoTimeout(5_000);
            var h2 = H2TestConnection.over(socket);
            requestWithOpenWindows(h2, "/big");
            byte[] ping = {0, 0, 8, H2TestConnection.TYPE_PING, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8};
            h2.rawBytes(slice(ping, 0, 6));
            h2.flush();
            pause(Duration.ofMillis(30)); // the stimulus: the rest of the PING comes in a second segment
            h2.rawBytes(slice(ping, 6, ping.length - 6));
            h2.flush();
            // The stimulus: read nothing, so the server's writer, and the PING ACK behind it, wait
            // three times readTimeout.
            pause(IDLE.multipliedBy(3));
            assertEquals(BIG, downloaded(h2), "the whole body, up to END_STREAM");
        }
    }

    /** Lets {@code duration} pass: what a client that takes its time does, with no condition to await. */
    private static void pause(Duration duration) throws InterruptedException {
        long deadline = System.nanoTime() + duration.toNanos();
        for (long left = duration.toNanos(); left > 0; left = deadline - System.nanoTime()) {
            if (Thread.interrupted()) throw new InterruptedException();
            LockSupport.parkNanos(left);
        }
    }

    @Test
    void aHeaderBlockInTimelyContinuationsIsServed() throws Exception {
        start(LONG, Duration.ofSeconds(2), null);
        try (var h2 = H2TestConnection.open(server.port())) {
            byte[] block = H2TestConnection.requestHeaders("GET", "/");
            int half = block.length / 2;
            h2.frame(H2TestConnection.TYPE_HEADERS, H2TestConnection.FLAG_END_STREAM, 1, slice(block, 0, half));
            h2.flush();
            h2.frame(H2TestConnection.TYPE_CONTINUATION, 0, 1, new byte[0]);
            h2.frame(
                    H2TestConnection.TYPE_CONTINUATION,
                    H2TestConnection.FLAG_END_HEADERS,
                    1,
                    slice(block, half, block.length - half));
            h2.flush();
            assertEquals("ok", h2.reply(1).body());
        }
    }

    // -------------------------------------------------------------------------
    // Preface and CONTINUATION rules
    // -------------------------------------------------------------------------

    @Test
    void aPrefaceNotFollowedBySettingsIsAProtocolError() throws Exception {
        start(LONG, LONG, null);
        try (var socket = connect()) {
            var h2 = H2TestConnection.over(socket);
            h2.preface();
            h2.frame(H2TestConnection.TYPE_PING, 0, 0, new byte[8]);
            h2.flush();
            var goaway = awaitClose(h2);
            assertNotNull(goaway, "GOAWAY before the close");
            assertEquals(H2TestConnection.PROTOCOL_ERROR, goaway.goawayErrorCode());
        }
    }

    @Test
    void aPrefaceFollowedBySettingsAckIsAProtocolError() throws Exception {
        start(LONG, LONG, null);
        try (var socket = connect()) {
            var h2 = H2TestConnection.over(socket);
            h2.preface();
            h2.frame(H2TestConnection.TYPE_SETTINGS, H2TestConnection.FLAG_ACK, 0, new byte[0]);
            h2.flush();
            var goaway = awaitClose(h2);
            assertNotNull(goaway, "GOAWAY before the close");
            assertEquals(H2TestConnection.PROTOCOL_ERROR, goaway.goawayErrorCode());
        }
    }

    /**
     * Empty CONTINUATION frames add nothing to the header block, yet each one costs the server a
     * frame: they are charged their frame header against the header block cap, so an endless run of
     * them ends the connection. The server closes with frames of the run unread, and its TCP reset
     * may discard the GOAWAY: the end of the connection is what is asserted, and the GOAWAY's code
     * when it arrives.
     */
    @Test
    void anEndlessRunOfEmptyContinuationsEndsTheConnection() throws Exception {
        start(LONG, LONG, null);
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.frame(
                    H2TestConnection.TYPE_HEADERS,
                    H2TestConnection.FLAG_END_STREAM,
                    1,
                    H2TestConnection.requestHeaders("GET", "/"));
            sendEmptyContinuations(h2, 1, 20_000);
            var goaway = awaitClose(h2);
            if (goaway != null) assertEquals(H2TestConnection.ENHANCE_YOUR_CALM, goaway.goawayErrorCode());
        }
    }

    // -------------------------------------------------------------------------

    private void start(Duration idleTimeout, Duration readTimeout, SSLContext tls) {
        start(idleTimeout, readTimeout, ServerConfig.DEFAULT.writeTimeout(), tls);
    }

    private void start(Duration idleTimeout, Duration readTimeout, Duration writeTimeout, SSLContext tls) {
        var builder = Server.builder()
                .port(0)
                .idleTimeout(idleTimeout)
                .readTimeout(readTimeout)
                .writeTimeout(writeTimeout)
                .handler(req -> {
                    if ("/big".equals(req.path())) return Response.ok(Body.of(new byte[BIG]));
                    if ("/park".equals(req.path())) {
                        handlerEntered.countDown();
                        try {
                            release.await(20, TimeUnit.SECONDS);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                        return Response.ok("parked");
                    }
                    return Response.ok("ok");
                });
        if (tls != null) builder.tls(tls);
        server = builder.build();
        server.start();
    }

    private Socket connect() throws IOException {
        var socket = new Socket();
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 5_000);
        socket.setSoTimeout(5_000);
        return socket;
    }

    private static void handshakeH2(SSLSocket socket) throws IOException {
        var params = socket.getSSLParameters();
        params.setApplicationProtocols(new String[] {"h2"});
        socket.setSSLParameters(params);
        socket.setSoTimeout(5_000);
        socket.startHandshake();
        assertEquals("h2", socket.getApplicationProtocol(), "ALPN must select h2");
    }

    /** Opens stream 1 on {@code /park}: its handler holds it open until the end of the test. */
    private void parkOneStream(H2TestConnection h2) throws Exception {
        h2.headers(1, true, H2TestConnection.requestHeaders("GET", "/park"));
        h2.flush();
        assertTrue(handlerEntered.await(5, TimeUnit.SECONDS), "the handler runs");
    }

    /** Sends a PING, reads its ACK, then waits 150 ms for the close; {@code false} once the connection ended. */
    private static boolean pingAndPause(H2TestConnection h2) throws IOException {
        return controlFrameAndPause(h2, H2TestConnection.TYPE_PING, new byte[8]);
    }

    /** Sends an empty SETTINGS, reads its ACK, then waits 150 ms for the close; {@code false} once the connection ended. */
    private static boolean settingsAndPause(H2TestConnection h2) throws IOException {
        return controlFrameAndPause(h2, H2TestConnection.TYPE_SETTINGS, new byte[0]);
    }

    private static boolean controlFrameAndPause(H2TestConnection h2, int type, byte[] payload) throws IOException {
        try {
            h2.frame(type, 0, 0, payload);
            h2.flush();
            H2TestConnection.Frame frame;
            do {
                frame = h2.read();
                if (frame.type() == H2TestConnection.TYPE_GOAWAY) return false;
            } while (frame.type() != type);
            frame = h2.poll(150);
            return frame == null || frame.type() != H2TestConnection.TYPE_GOAWAY;
        } catch (EOFException | SocketException _) {
            return false; // closed
        }
    }

    /** Writes {@code count} empty CONTINUATION frames in one go; a write failing once the server closed is expected. */
    private static void sendEmptyContinuations(H2TestConnection h2, int streamId, int count) {
        byte[] frame = {0, 0, 0, H2TestConnection.TYPE_CONTINUATION, 0, 0, 0, 0, (byte) streamId};
        byte[] run = new byte[frame.length * count];
        for (int i = 0; i < count; i++) System.arraycopy(frame, 0, run, i * frame.length, frame.length);
        try {
            h2.rawBytes(run);
            h2.flush();
        } catch (IOException _) {
            // the server ended the connection before it read the whole run
        }
    }

    /** Asserts the server closes the connection within 5 s. */
    private static void assertClosed(H2TestConnection h2) throws IOException {
        awaitClose(h2);
    }

    /**
     * Reads the server's frames until it closes the connection, each read bounded by 5 s.
     *
     * @return the GOAWAY it sent, or {@code null} when it closed without one
     * @throws AssertionError when the connection is still open after 5 s without a frame
     */
    private static H2TestConnection.Frame awaitClose(H2TestConnection h2) throws IOException {
        H2TestConnection.Frame goaway = null;
        while (true) {
            H2TestConnection.Frame frame;
            try {
                frame = h2.read();
            } catch (EOFException | SocketException _) {
                return goaway;
            } catch (SocketTimeoutException e) {
                throw new AssertionError("the connection is still open 5 s after its last frame", e);
            }
            if (frame.type() == H2TestConnection.TYPE_GOAWAY) goaway = frame;
        }
    }

    /**
     * A peer that stalls mid-frame gets {@code GOAWAY(ENHANCE_YOUR_CALM)}, not {@code NO_ERROR}, naming
     * the last stream served.
     */
    private static void assertStalledPeerGoaway(H2TestConnection.Frame goaway, int lastServed) {
        assertNotNull(goaway, "GOAWAY before the close");
        assertEquals(H2TestConnection.ENHANCE_YOUR_CALM, goaway.goawayErrorCode(), "ENHANCE_YOUR_CALM");
        assertEquals(lastServed, lastStreamId(goaway), "the last stream served");
    }

    /** The preface, SETTINGS with the largest stream window, the connection window opened, then GET {@code path}. */
    private static void requestWithOpenWindows(H2TestConnection h2, String path) throws IOException {
        h2.preface();
        h2.frame(
                H2TestConnection.TYPE_SETTINGS,
                0,
                0,
                H2TestConnection.setting(SETTINGS_INITIAL_WINDOW_SIZE, MAX_WINDOW));
        h2.frame(
                H2TestConnection.TYPE_WINDOW_UPDATE,
                0,
                0,
                ByteBuffer.allocate(4).putInt(MAX_WINDOW - DEFAULT_WINDOW).array());
        h2.headers(1, true, H2TestConnection.requestHeaders("GET", path));
        h2.flush();
    }

    /** Reads the DATA of stream 1 up to its END_STREAM; a GOAWAY, a reset or the end of the connection fails. */
    private static long downloaded(H2TestConnection h2) throws IOException {
        long received = 0;
        while (true) {
            H2TestConnection.Frame frame;
            try {
                frame = h2.read();
            } catch (EOFException | SocketException e) {
                throw new AssertionError("the connection ended after " + received + " bytes of the body", e);
            }
            if (frame.type() == H2TestConnection.TYPE_GOAWAY || frame.type() == H2TestConnection.TYPE_RST_STREAM) {
                throw new AssertionError("frame type " + frame.type() + " after " + received + " bytes of the body");
            }
            if (frame.type() == H2TestConnection.TYPE_DATA && frame.streamId() == 1) {
                received += frame.payload().length;
                if (frame.endStream()) return received;
            }
        }
    }

    private static int lastStreamId(H2TestConnection.Frame goaway) {
        return ByteBuffer.wrap(goaway.payload(), 0, 4).getInt() & 0x7FFFFFFF;
    }

    private static byte[] slice(byte[] bytes, int from, int length) {
        byte[] part = new byte[length];
        System.arraycopy(bytes, from, part, 0, length);
        return part;
    }
}
