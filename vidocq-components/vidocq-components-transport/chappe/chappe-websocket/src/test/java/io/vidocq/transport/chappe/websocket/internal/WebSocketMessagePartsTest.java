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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.websocket.CloseCodes;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A message received, or sent, in parts: one per frame, held nowhere (RFC 6455 §5.4). */
@Timeout(value = 30, unit = SECONDS)
class WebSocketMessagePartsTest {

    private static final int TEXT = WebSocketFrame.OP_TEXT;
    private static final int BINARY = WebSocketFrame.OP_BINARY;
    private static final int CONTINUATION = WebSocketFrame.OP_CONTINUATION;

    // -- Received --

    @Test
    void eachFrameOfATextIsAPart() throws Exception {
        try (var session = new Session(true)) {
            session.send(false, TEXT, "one ");
            assertEquals("text one |false", session.next(), "before the rest of the message came");
            session.send(false, CONTINUATION, "two ");
            session.send(true, WebSocketFrame.OP_PING, "between");
            session.send(true, CONTINUATION, "three");

            assertEquals("text two |false", session.next());
            assertEquals("text three|true", session.next());
        }
    }

    @Test
    void eachFrameOfABinaryMessageIsAPart() throws Exception {
        try (var session = new Session(true)) {
            session.send(false, BINARY, "one ");
            session.send(true, CONTINUATION, "");

            assertEquals("binary one |false", session.next());
            assertEquals("binary |true", session.next());
        }
    }

    @Test
    void aMessageOfOneFrameIsWhole() throws Exception {
        try (var session = new Session(true)) {
            session.send(true, TEXT, "all");
            session.send(true, BINARY, "all");

            assertEquals("text all", session.next());
            assertEquals("binary all", session.next());
        }
    }

    @Test
    void aHandlerThatDoesNotAskGetsTheMessageWhole() throws Exception {
        try (var session = new Session(false)) {
            session.send(false, TEXT, "one ");
            session.send(true, CONTINUATION, "piece");

            assertEquals("text one piece", session.next());
        }
    }

    /** The four bytes of the character come one frame at a time: only the last frame completes it. */
    @Test
    void aCharacterSplitBetweenFramesComesWhole() throws Exception {
        byte[] smile = "\uD83D\uDE00".getBytes(StandardCharsets.UTF_8);
        try (var session = new Session(true)) {
            session.send(false, TEXT, new byte[] {'a', smile[0]});
            session.send(false, CONTINUATION, new byte[] {smile[1]});
            session.send(false, CONTINUATION, new byte[] {smile[2]});
            session.send(true, CONTINUATION, new byte[] {smile[3], 'b'});

            assertEquals("text a|false", session.next());
            assertEquals("text \uD83D\uDE00b|true", session.next());
        }
    }

    @Test
    void aTextThatEndsInsideACharacterIsRefused() throws Exception {
        try (var session = new Session(true)) {
            session.send(false, TEXT, "a");
            session.send(true, CONTINUATION, new byte[] {(byte) 0xC3});

            assertEquals("text a|false", session.next());
            assertEquals(CloseCodes.INVALID_PAYLOAD_DATA, session.closeCode.get(10, SECONDS));
        }
    }

    @Test
    void aPartThatIsNotUtf8IsRefusedAtOnce() throws Exception {
        try (var session = new Session(true)) {
            session.send(false, TEXT, new byte[] {'a', (byte) 0xFF, 'b'});

            assertEquals(CloseCodes.INVALID_PAYLOAD_DATA, session.closeCode.get(10, SECONDS));
            assertNull(session.received.poll());
        }
    }

    @Test
    void anotherMessageBetweenTwoPartsIsRefused() throws Exception {
        try (var session = new Session(true)) {
            session.send(false, TEXT, "a");
            session.send(true, TEXT, "b");

            assertEquals("text a|false", session.next());
            assertEquals(CloseCodes.PROTOCOL_ERROR, session.closeCode.get(10, SECONDS));
        }
    }

    /** Nothing is held from one part to the next: the limit is the one of a frame. */
    @Test
    void theLimitBoundsEachPartNotTheirSum() throws Exception {
        try (var session = new Session(true)) {
            session.socket.get(10, SECONDS).maxMessageSize(4);
            session.send(false, BINARY, "1234");
            session.send(false, CONTINUATION, "5678");
            session.send(false, CONTINUATION, "12345");

            assertEquals("binary 1234|false", session.next());
            assertEquals("binary 5678|false", session.next());
            assertEquals(CloseCodes.MESSAGE_TOO_BIG, session.closeCode.get(10, SECONDS));
        }
    }

    /** The deadline of a message bounds how long it is held, and a message in parts is not. */
    @Test
    void aMessageInPartsHasNoDeadline() throws Exception {
        try (var session = new Session(true, Duration.ofMillis(1))) {
            session.send(false, TEXT, "a");
            assertEquals("text a|false", session.next());
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
            session.send(true, CONTINUATION, "b");

            assertEquals("text b|true", session.next());
            assertFalse(session.closeCode.isDone());
        }
    }

    // -- Sent --

    @Test
    void eachPartSentIsAFrame() throws Exception {
        try (var session = new Session(false)) {
            WebSocket socket = session.socket.get(10, SECONDS);

            socket.sendTextPart("one ", false);
            socket.sendPing(ByteBuffer.wrap(new byte[] {'p'}));
            socket.sendTextPart("two ", false);
            socket.sendTextPart("", true);
            socket.sendBinaryPart(ByteBuffer.wrap(new byte[] {'3'}), false);
            socket.sendBinaryPart(ByteBuffer.wrap(new byte[] {'4'}), true);
            socket.sendTextPart("alone", true);
            socket.sendText("whole");

            session.expect(false, TEXT, "one ");
            session.expect(true, WebSocketFrame.OP_PING, "p");
            session.expect(false, CONTINUATION, "two ");
            session.expect(true, CONTINUATION, "");
            session.expect(false, BINARY, "3");
            session.expect(true, CONTINUATION, "4");
            session.expect(true, TEXT, "alone");
            session.expect(true, TEXT, "whole");
        }
    }

    @Test
    void noOtherMessageGoesBetweenTwoParts() throws Exception {
        try (var session = new Session(false)) {
            WebSocket socket = session.socket.get(10, SECONDS);
            ByteBuffer data = ByteBuffer.wrap(new byte[] {1});

            socket.sendTextPart("a", false);

            assertThrows(IllegalStateException.class, () -> socket.sendText("other"));
            assertThrows(IllegalStateException.class, () -> socket.sendBinary(data));
            assertThrows(IllegalStateException.class, () -> socket.sendBinaryPart(data, true));
            assertEquals(1, data.remaining(), "nothing was read of it");
            socket.sendTextPart("b", true);
            socket.sendBinary(data);
            session.expect(false, TEXT, "a");
            session.expect(true, CONTINUATION, "b");
            session.expect(true, BINARY, "\u0001");
        }
    }

    @Test
    void aSurrogatePairSplitBetweenPartsGoesOutWhole() throws Exception {
        try (var session = new Session(false)) {
            WebSocket socket = session.socket.get(10, SECONDS);

            socket.sendTextPart("a\uD83D", false);
            socket.sendTextPart("", false);
            socket.sendTextPart("\uDE00b", true);
            socket.sendTextPart("c\uD83D", true);

            session.expect(false, TEXT, "a");
            session.expect(false, CONTINUATION, "");
            session.expect(true, CONTINUATION, "\uD83D\uDE00b");
            session.expect(true, TEXT, "c?");
        }
    }

    @Test
    void noPartFollowsTheCloseFrame() throws Exception {
        try (var session = new Session(false)) {
            WebSocket socket = session.socket.get(10, SECONDS);
            socket.sendTextPart("a", false);
            socket.close();

            assertThrows(IOException.class, () -> socket.sendTextPart("b", true));
        }
    }

    /** A session over two pipes: the test is its peer, a client. */
    private static final class Session implements AutoCloseable {
        final CompletableFuture<WebSocket> socket = new CompletableFuture<>();
        final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        /** What the handler was given, in order. */
        final LinkedBlockingQueue<String> received = new LinkedBlockingQueue<>();

        private final Pipe toServer;
        private final Pipe toClient;

        Session(boolean parts) throws IOException {
            this(parts, Duration.ZERO);
        }

        Session(boolean parts, Duration messageTimeout) throws IOException {
            toServer = Pipe.open();
            toClient = Pipe.open();
            Closeable close = () -> {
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
                    new Recorder(parts),
                    new HttpRequestImpl(),
                    null,
                    () -> {});
            Thread.ofVirtual().start(connection::run);
        }

        String next() throws InterruptedException {
            String event = received.poll(10, SECONDS);
            assertNotNull(event, "the handler was given nothing");
            return event;
        }

        void send(boolean fin, int opcode, String payload) throws IOException {
            send(fin, opcode, payload.getBytes(StandardCharsets.UTF_8));
        }

        void send(boolean fin, int opcode, byte[] payload) throws IOException {
            ByteBuffer frame = ByteBuffer.wrap(WebSocketFrameReaderTest.concat(
                    WebSocketFrameReaderTest.header(fin, opcode, payload.length),
                    WebSocketFrameReaderTest.masked(payload)));
            while (frame.hasRemaining()) toServer.sink().write(frame);
        }

        /** The next frame the server wrote, at most 125 bytes. */
        void expect(boolean fin, int opcode, String payload) throws IOException {
            byte[] head = read(2);
            byte[] body = read(head[1] & 0x7F);
            assertEquals((fin ? 0x80 : 0) | opcode, head[0] & 0xFF, "the first byte of the frame of " + payload);
            assertArrayEquals(payload.getBytes(StandardCharsets.UTF_8), body);
        }

        private byte[] read(int n) throws IOException {
            var buffer = ByteBuffer.allocate(n);
            while (buffer.hasRemaining()) {
                if (toClient.source().read(buffer) < 0) throw new EOFException("the server closed");
            }
            return buffer.array();
        }

        @Override
        public void close() throws IOException {
            toServer.sink().close();
            toClient.source().close();
        }

        private final class Recorder implements WebSocketHandler {
            private final boolean parts;

            private Recorder(boolean parts) {
                this.parts = parts;
            }

            @Override
            public void onOpen(WebSocket opened, Request request) {
                socket.complete(opened);
            }

            @Override
            public boolean takesParts(WebSocket ws, boolean text) {
                return parts;
            }

            @Override
            public void onText(WebSocket ws, String message) {
                received.add("text " + message);
            }

            @Override
            public void onBinary(WebSocket ws, ByteBuffer data) {
                received.add("binary " + StandardCharsets.UTF_8.decode(data));
            }

            @Override
            public void onTextPart(WebSocket ws, String part, boolean last) {
                received.add("text " + part + "|" + last);
            }

            @Override
            public void onBinaryPart(WebSocket ws, ByteBuffer part, boolean last) {
                received.add("binary " + StandardCharsets.UTF_8.decode(part) + "|" + last);
            }

            @Override
            public void onClose(WebSocket ws, int code, String reason) {
                closeCode.complete(code);
            }
        }
    }
}
