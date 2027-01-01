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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.websocket.CloseCodes;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A message partly received has a deadline of its own, counted from its first fragment: a peer that keeps the
 * connection alive with Pongs or empty fragments does not hold what the message assembled for ever. A session idle
 * between two messages is not bound by it, and a message that keeps progressing is delivered within it.
 */
@Timeout(value = 30, unit = SECONDS)
class WebSocketPartialMessageTest {

    /** The time a message may take, where the test lets it pass. */
    private static final Duration MESSAGE_TIMEOUT = Duration.ofMillis(600);

    /** The time a message may take, where the test needs it to finish on a loaded machine. */
    private static final Duration ROOMY = Duration.ofSeconds(5);

    /** The peer's gap between two frames, well inside {@link #MESSAGE_TIMEOUT}. */
    private static final Duration GAP = Duration.ofMillis(100);

    @Test
    void pongsDoNotExtendTheDeadline() throws Exception {
        try (var session = new Session(MESSAGE_TIMEOUT)) {
            long start = System.nanoTime();
            session.send(false, WebSocketFrame.OP_TEXT, "start".getBytes(StandardCharsets.UTF_8));

            session.keepSending(WebSocketFrame.OP_PONG, true, new byte[0]);

            assertClosedWith(session, CloseCodes.POLICY_VIOLATION);
            assertTrue(
                    Duration.ofNanos(System.nanoTime() - start).compareTo(MESSAGE_TIMEOUT.dividedBy(2)) > 0,
                    "the message had its time: it was not cut at once");
            assertEquals(0, session.messages.size(), "the message never completed");
        }
    }

    /** A message of one frame whose payload comes a byte at a time is bounded from the frame's header. */
    @Test
    void aFrameWhosePayloadTricklesIsClosedAtTheDeadline() throws Exception {
        try (var session = new Session(MESSAGE_TIMEOUT)) {
            session.trickle(true, WebSocketFrame.OP_TEXT, new byte[100]);

            assertClosedWith(session, CloseCodes.POLICY_VIOLATION);
            assertEquals(0, session.messages.size(), "the message never completed");
        }
    }

    /** The first fragment of a message, while its payload trickles, is bounded too. */
    @Test
    void aFirstFragmentWhosePayloadTricklesIsClosedAtTheDeadline() throws Exception {
        try (var session = new Session(MESSAGE_TIMEOUT)) {
            session.trickle(false, WebSocketFrame.OP_BINARY, new byte[100]);

            assertClosedWith(session, CloseCodes.POLICY_VIOLATION);
        }
    }

    @Test
    void aFrameWhosePayloadTricklesWithinTheDeadlineIsDelivered() throws Exception {
        try (var session = new Session(ROOMY)) {
            session.trickle(true, WebSocketFrame.OP_TEXT, "slow".getBytes(StandardCharsets.UTF_8));

            assertEquals("slow", session.messages.poll(10, SECONDS));
            parkFor(GAP.multipliedBy(2));
            session.send(true, WebSocketFrame.OP_TEXT, "next".getBytes(StandardCharsets.UTF_8));
            assertEquals("next", session.messages.poll(10, SECONDS));
            assertFalse(session.closeCode.isDone(), "the session goes on");
        }
    }

    @Test
    void emptyContinuationFramesDoNotExtendTheDeadline() throws Exception {
        try (var session = new Session(MESSAGE_TIMEOUT)) {
            session.send(false, WebSocketFrame.OP_TEXT, "start".getBytes(StandardCharsets.UTF_8));

            session.keepSending(WebSocketFrame.OP_CONTINUATION, false, new byte[0]);

            assertClosedWith(session, CloseCodes.POLICY_VIOLATION);
        }
    }

    @Test
    void aPeerThatSendsNothingMoreIsClosedWithTheSameCode() throws Exception {
        try (var session = new Session(MESSAGE_TIMEOUT)) {
            session.send(false, WebSocketFrame.OP_BINARY, new byte[] {1, 2, 3});

            assertClosedWith(session, CloseCodes.POLICY_VIOLATION);
        }
    }

    @Test
    void aMessageThatKeepsProgressingWithinTheDeadlineIsDelivered() throws Exception {
        try (var session = new Session(ROOMY)) {
            session.send(false, WebSocketFrame.OP_TEXT, "slow ".getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 8; i++) {
                parkFor(GAP);
                session.send(false, WebSocketFrame.OP_CONTINUATION, "and ".getBytes(StandardCharsets.UTF_8));
            }
            session.send(true, WebSocketFrame.OP_CONTINUATION, "steady".getBytes(StandardCharsets.UTF_8));

            assertEquals("slow and and and and and and and and steady", session.messages.poll(10, SECONDS));
            assertFalse(session.closeCode.isDone(), "the session goes on");
        }
    }

    @Test
    void theDeadlineStartsAgainWithEachMessage() throws Exception {
        try (var session = new Session(MESSAGE_TIMEOUT)) {
            session.send(false, WebSocketFrame.OP_TEXT, "one ".getBytes(StandardCharsets.UTF_8));
            session.send(true, WebSocketFrame.OP_CONTINUATION, "piece".getBytes(StandardCharsets.UTF_8));
            assertEquals("one piece", session.messages.poll(10, SECONDS));

            parkFor(MESSAGE_TIMEOUT.multipliedBy(2));

            session.send(false, WebSocketFrame.OP_TEXT, "two ".getBytes(StandardCharsets.UTF_8));
            session.send(true, WebSocketFrame.OP_CONTINUATION, "pieces".getBytes(StandardCharsets.UTF_8));
            assertEquals("two pieces", session.messages.poll(10, SECONDS));
            assertFalse(session.closeCode.isDone(), "the time between two messages is not a message's");
        }
    }

    /** A session that is idle between messages, and keeps its pings answered, lives as long as its peer does. */
    @Test
    void anIdleSessionWithNoPartialMessageIsNotClosed() throws Exception {
        try (var session = new Session(MESSAGE_TIMEOUT)) {
            session.keepSending(WebSocketFrame.OP_PING, true, new byte[0]);
            parkFor(MESSAGE_TIMEOUT.multipliedBy(4));
            session.stopSending();

            session.send(true, WebSocketFrame.OP_TEXT, "still here".getBytes(StandardCharsets.UTF_8));

            assertEquals("still here", session.messages.poll(10, SECONDS));
            assertFalse(session.closeCode.isDone());
        }
    }

    @Test
    void noDeadlineWithoutATimeout() throws Exception {
        try (var session = new Session(Duration.ZERO)) {
            session.send(false, WebSocketFrame.OP_TEXT, "a".getBytes(StandardCharsets.UTF_8));
            parkFor(MESSAGE_TIMEOUT.multipliedBy(2));
            session.send(true, WebSocketFrame.OP_CONTINUATION, "b".getBytes(StandardCharsets.UTF_8));

            assertEquals("ab", session.messages.poll(10, SECONDS));
        }
    }

    /** The server's Close frame says 1008, and {@code onClose} reports it. */
    private static void assertClosedWith(Session session, int code) throws Exception {
        assertEquals(code, session.closeCode.get(10, SECONDS));
        Frame frame = session.nextCloseFrame();
        assertEquals(code, frame.closeCode(), "the Close frame the peer was sent");
    }

    private static void parkFor(Duration duration) {
        long deadline = System.nanoTime() + duration.toNanos();
        for (long left = duration.toNanos(); left > 0L; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }

    /** A frame the server wrote: unmasked, at most 125 bytes. */
    private record Frame(int opcode, ByteBuffer payload) {
        int closeCode() {
            assertEquals(WebSocketFrame.OP_CLOSE, opcode, "a Close frame");
            return payload.getShort(0) & 0xFFFF;
        }
    }

    /** A session over two pipes: the test is its peer. */
    private static final class Session implements AutoCloseable {
        final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        final java.util.concurrent.LinkedBlockingQueue<String> messages =
                new java.util.concurrent.LinkedBlockingQueue<>();
        private final Pipe toServer;
        private final Pipe toClient;
        private volatile boolean sending;
        private Thread sender;

        Session(Duration messageTimeout) throws IOException {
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
                    toServer.source(),
                    messageTimeout,
                    new WebSocketHandler() {
                        @Override
                        public void onOpen(WebSocket socket, Request request) {
                            socket.idleTimeout(Duration.ofMinutes(5));
                        }

                        @Override
                        public void onText(WebSocket socket, String message) {
                            messages.add(message);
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

        /** Sends a frame every {@link #GAP} until {@link #stopSending()} or the connection ends. */
        void keepSending(int opcode, boolean fin, byte[] payload) {
            sending = true;
            sender = Thread.ofVirtual().start(() -> {
                try {
                    while (sending) {
                        send(fin, opcode, payload);
                        parkFor(GAP);
                    }
                } catch (IOException _) {
                    // the server closed the connection: what the test waits for
                }
            });
        }

        /**
         * Sends the header of a frame at once, then its payload a byte every {@link #GAP}, on a thread of its own,
         * until the payload is sent or the connection ends.
         */
        void trickle(boolean fin, int opcode, byte[] payload) throws IOException {
            byte[] frame = WebSocketFrameReaderTest.concat(
                    WebSocketFrameReaderTest.header(fin, opcode, payload.length),
                    WebSocketFrameReaderTest.masked(payload));
            int head = frame.length - payload.length;
            write(ByteBuffer.wrap(frame, 0, head));
            Thread.ofVirtual().start(() -> {
                try {
                    for (int i = head; i < frame.length; i++) {
                        parkFor(GAP);
                        write(ByteBuffer.wrap(frame, i, 1));
                    }
                } catch (IOException _) {
                    // the server closed the connection: what the test may wait for
                }
            });
        }

        private synchronized void write(ByteBuffer bytes) throws IOException {
            while (bytes.hasRemaining()) toServer.sink().write(bytes);
        }

        void stopSending() throws InterruptedException {
            sending = false;
            if (sender != null) sender.join();
        }

        /** The server's next Close frame: what it wrote before it, a Pong for a Ping, is skipped. */
        Frame nextCloseFrame() throws IOException {
            Frame frame = nextFrame();
            while (frame.opcode() != WebSocketFrame.OP_CLOSE) frame = nextFrame();
            return frame;
        }

        private Frame nextFrame() throws IOException {
            byte[] head = read(2);
            int length = head[1] & 0x7F;
            return new Frame(head[0] & 0x0F, ByteBuffer.wrap(read(length)));
        }

        synchronized void send(boolean fin, int opcode, byte[] payload) throws IOException {
            ByteBuffer frame = ByteBuffer.wrap(WebSocketFrameReaderTest.concat(
                    WebSocketFrameReaderTest.header(fin, opcode, payload.length),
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
            sending = false;
            toServer.sink().close();
            toClient.source().close();
        }
    }
}
