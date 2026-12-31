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
package io.vidocq.transport.chappe.websocket.internal;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.websocket.CloseCodes;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A session whose peer sends nothing is pinged after half its idle timeout, and closed with 1001 once the whole
 * timeout passed without a byte; a peer that answers the ping keeps it (BUG-20261210-1).
 */
@Timeout(value = 30, unit = java.util.concurrent.TimeUnit.SECONDS)
class WebSocketIdleTimeoutTest {

    /** For the tests where nothing has to happen in time: a silent peer, a busy handler. */
    private static final Duration SHORT = Duration.ofMillis(400);

    /** For the tests where the peer or the application must act within half the timeout. */
    private static final Duration ROOMY = Duration.ofSeconds(4);

    @Test
    void aSilentPeerIsPingedThenClosedWithGoingAway() throws Exception {
        try (var session = new Session(SHORT)) {
            assertEquals(WebSocketFrame.OP_PING, session.nextFrame().opcode());

            Frame close = session.nextFrame();

            assertEquals(WebSocketFrame.OP_CLOSE, close.opcode());
            assertEquals(CloseCodes.GOING_AWAY, close.closeCode());
            assertEquals("idle timeout", close.closeReason());
            assertEquals(CloseCodes.ABNORMAL_CLOSURE, session.closeCode.get(10, SECONDS), "the peer never answered");
        }
    }

    /** The peer has half the timeout to answer the ping: long enough for a loaded machine. */
    @Test
    void aPeerThatAnswersThePingKeepsTheSession() throws Exception {
        try (var session = new Session(ROOMY)) {
            Frame ping = session.nextFrame();
            assertEquals(WebSocketFrame.OP_PING, ping.opcode());
            session.send(WebSocketFrame.OP_PONG, ping.bytes());

            assertEquals(WebSocketFrame.OP_PING, session.nextFrame().opcode(), "the pong restarted the idle time");
            session.closeNormally();
        }
    }

    /**
     * A handler runs on the thread that reads the peer: while it runs, nothing is read, and that time is not idle
     * time. A handler that streams an answer for longer than the timeout keeps its session.
     */
    @Test
    void aHandlerBusyForLongerThanTheTimeoutKeepsTheSession() throws Exception {
        var release = new CountDownLatch(1);
        try (var session = new Session(SHORT, new WebSocketHandler() {
            @Override
            public void onText(WebSocket socket, String message) throws IOException {
                socket.sendText("working");
                try {
                    if (!release.await(20, SECONDS)) throw new IOException("never released");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                socket.sendText("done");
            }
        })) {
            session.send(WebSocketFrame.OP_TEXT, "go".getBytes(StandardCharsets.UTF_8));
            assertEquals("working", session.nextFrame().text());

            parkFor(SHORT.multipliedBy(3));
            release.countDown();

            assertEquals("done", session.nextFrame().text(), "no Ping nor Close while the handler ran");
            session.closeNormally();
        }
    }

    /** What the application sends to a silent peer counts as activity: the session is pinged again, not closed. */
    @Test
    void whatTheApplicationSendsKeepsTheSession() throws Exception {
        try (var session = new Session(ROOMY)) {
            WebSocket socket = session.opened.get(10, SECONDS);
            assertEquals(WebSocketFrame.OP_PING, session.nextFrame().opcode());

            socket.sendText("news");

            assertEquals("news", session.nextFrame().text());
            assertEquals(WebSocketFrame.OP_PING, session.nextFrame().opcode(), "the text restarted the idle time");
            session.closeNormally();
        }
    }

    /** The pong that answers the server's own keep-alive ping is not the application's: its handler never sees it. */
    @Test
    void thePongOfTheIdlePingDoesNotReachTheHandler() throws Exception {
        var pongs = new LinkedBlockingQueue<String>();
        try (var session = new Session(ROOMY, new WebSocketHandler() {
            @Override
            public void onPong(WebSocket socket, ByteBuffer payload) {
                pongs.add(StandardCharsets.UTF_8.decode(payload).toString());
            }
        })) {
            Frame ping = session.nextFrame();
            assertEquals(WebSocketFrame.OP_PING, ping.opcode());

            session.send(WebSocketFrame.OP_PONG, ping.bytes());
            session.send(WebSocketFrame.OP_PONG, "app".getBytes(StandardCharsets.UTF_8));

            assertEquals("app", pongs.poll(10, SECONDS), "only the pong the application did not ask for");
            session.closeNormally();
        }
    }

    /** Waits for {@code duration} without {@code Thread.sleep}. */
    private static void parkFor(Duration duration) {
        long deadline = System.nanoTime() + duration.toNanos();
        for (long left = duration.toNanos(); left > 0L; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }

    @Test
    void aTimeoutSetOnceTheSessionRunsApplies() throws Exception {
        try (var session = new Session(Duration.ZERO)) {
            session.opened.get(10, SECONDS).idleTimeout(SHORT);

            assertEquals(WebSocketFrame.OP_PING, session.nextFrame().opcode());
        }
    }

    @Test
    void theTimeoutIsReadAsItWasSet() {
        var ws = new WebSocketConnection(
                Channels.newChannel(java.io.InputStream.nullInputStream()),
                Channels.newChannel(java.io.OutputStream.nullOutputStream()),
                () -> {},
                ByteBuffer.allocate(16).flip(),
                new WebSocketHandler() {},
                new HttpRequestImpl(),
                null);

        assertEquals(WebSocket.DEFAULT_IDLE_TIMEOUT, ws.idleTimeout());
        ws.idleTimeout(Duration.ofSeconds(5));
        assertEquals(Duration.ofSeconds(5), ws.idleTimeout());
        ws.idleTimeout(Duration.ofSeconds(-1));
        assertEquals(Duration.ZERO, ws.idleTimeout());
        ws.idleTimeout(java.time.temporal.ChronoUnit.FOREVER.getDuration());
        assertEquals(Duration.ofNanos(Long.MAX_VALUE / 4), ws.idleTimeout());
        assertThrows(NullPointerException.class, () -> ws.idleTimeout(null));
    }

    /** A frame the server wrote: unmasked, at most 125 bytes. */
    private record Frame(int opcode, ByteBuffer payload) {
        int closeCode() {
            return payload.getShort(0) & 0xFFFF;
        }

        String closeReason() {
            var reason = payload.duplicate().position(2);
            return StandardCharsets.UTF_8.decode(reason).toString();
        }

        String text() {
            assertEquals(WebSocketFrame.OP_TEXT, opcode, "a text frame");
            return StandardCharsets.UTF_8.decode(payload.duplicate()).toString();
        }

        byte[] bytes() {
            var bytes = new byte[payload.remaining()];
            payload.duplicate().get(bytes);
            return bytes;
        }
    }

    /** A session over two pipes: the test is its peer. */
    private static final class Session implements AutoCloseable {
        final CompletableFuture<WebSocket> opened = new CompletableFuture<>();
        final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        private final Pipe toServer;
        private final Pipe toClient;

        Session(Duration idleTimeout) throws IOException {
            this(idleTimeout, new WebSocketHandler() {});
        }

        /** @param application gets the messages and the pongs of the peer */
        Session(Duration idleTimeout, WebSocketHandler application) throws IOException {
            toServer = Pipe.open();
            toClient = Pipe.open();
            java.io.Closeable close = () -> {
                toServer.source().close();
                toClient.sink().close();
            };
            var connection = new WebSocketConnection(
                    new WebSocketChannels(
                            toServer.source(),
                            toClient.sink(),
                            close,
                            ByteBuffer.allocate(1024).flip(),
                            close),
                    new WebSocketHandler() {
                        @Override
                        public void onOpen(WebSocket socket, io.vidocq.transport.chappe.api.Request request) {
                            socket.idleTimeout(idleTimeout);
                            opened.complete(socket);
                        }

                        @Override
                        public void onText(WebSocket socket, String message) throws Exception {
                            application.onText(socket, message);
                        }

                        @Override
                        public void onPong(WebSocket socket, ByteBuffer payload) throws Exception {
                            application.onPong(socket, payload);
                        }

                        @Override
                        public void onClose(WebSocket socket, int code, String reason) {
                            closeCode.complete(code);
                        }
                    },
                    new HttpRequestImpl(),
                    null,
                    () -> {});
            Thread.ofVirtual().start(connection::run);
        }

        Frame nextFrame() throws IOException {
            byte[] head = read(2);
            int length = head[1] & 0x7F;
            return new Frame(head[0] & 0x0F, ByteBuffer.wrap(read(length)));
        }

        /** Sends a Close with 1000 and reads up to the server's, answering the pings met on the way. */
        void closeNormally() throws Exception {
            send(WebSocketFrame.OP_CLOSE, new byte[] {0x03, (byte) 0xE8});
            Frame frame = nextFrame();
            while (frame.opcode() == WebSocketFrame.OP_PING) {
                frame = nextFrame();
            }
            assertEquals(WebSocketFrame.OP_CLOSE, frame.opcode());
            assertEquals(CloseCodes.NORMAL_CLOSURE, closeCode.get(10, SECONDS));
        }

        void send(int opcode, byte[] payload) throws IOException {
            ByteBuffer frame = ByteBuffer.wrap(WebSocketFrameReaderTest.concat(
                    WebSocketFrameReaderTest.header(true, opcode, payload.length),
                    WebSocketFrameReaderTest.masked(payload)));
            while (frame.hasRemaining()) toServer.sink().write(frame);
        }

        private byte[] read(int n) throws IOException {
            var buffer = ByteBuffer.allocate(n);
            while (buffer.hasRemaining()) {
                if (toClient.source().read(buffer) < 0) throw new java.io.EOFException("the server closed");
            }
            return buffer.array();
        }

        @Override
        public void close() throws IOException {
            toServer.sink().close();
            toClient.source().close();
        }
    }
}
