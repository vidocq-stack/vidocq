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
package io.vidocq.chappe.http.ws;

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

import io.vidocq.chappe.api.CloseCodes;
import io.vidocq.chappe.api.WebSocket;
import io.vidocq.chappe.api.WebSocketHandler;
import io.vidocq.chappe.http.HttpRequestImpl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A session whose peer sends nothing is pinged after half its idle timeout, and closed with 1001 once the whole
 * timeout passed without a byte; a peer that answers the ping keeps it (BUG-20261210-1).
 */
@Timeout(value = 30, unit = java.util.concurrent.TimeUnit.SECONDS)
class WebSocketIdleTimeoutTest {

    private static final Duration SHORT = Duration.ofMillis(400);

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

    @Test
    void aPeerThatAnswersThePingKeepsTheSession() throws Exception {
        try (var session = new Session(SHORT)) {
            assertEquals(WebSocketFrame.OP_PING, session.nextFrame().opcode());
            session.send(WebSocketFrame.OP_PONG, new byte[0]);

            assertEquals(WebSocketFrame.OP_PING, session.nextFrame().opcode(), "the pong restarted the idle time");
            session.send(WebSocketFrame.OP_CLOSE, new byte[] {0x03, (byte) 0xE8});

            assertEquals(WebSocketFrame.OP_CLOSE, session.nextFrame().opcode());
            assertEquals(CloseCodes.NORMAL_CLOSURE, session.closeCode.get(10, SECONDS));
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
    }

    /** A session over two pipes: the test is its peer. */
    private static final class Session implements AutoCloseable {
        final CompletableFuture<WebSocket> opened = new CompletableFuture<>();
        final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        private final Pipe toServer = Pipe.open();
        private final Pipe toClient = Pipe.open();

        Session(Duration idleTimeout) throws IOException {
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
                        public void onOpen(WebSocket socket, io.vidocq.chappe.api.Request request) {
                            socket.idleTimeout(idleTimeout);
                            opened.complete(socket);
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
