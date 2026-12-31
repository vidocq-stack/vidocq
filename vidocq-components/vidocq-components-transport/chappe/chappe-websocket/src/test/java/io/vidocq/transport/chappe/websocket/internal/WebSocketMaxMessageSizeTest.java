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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;

import org.junit.jupiter.api.Test;

/** {@link WebSocket#maxMessageSize(int)} on Chappe's connection (BUG-20261203-20). */
class WebSocketMaxMessageSizeTest {

    private final WebSocketConnection ws = new WebSocketConnection(
            Channels.newChannel(InputStream.nullInputStream()),
            Channels.newChannel(OutputStream.nullOutputStream()),
            () -> {},
            ByteBuffer.allocate(16).flip(),
            new WebSocketHandler() {},
            new HttpRequestImpl(),
            null);

    @Test
    void aNewConnectionAcceptsMessagesUpToTheDefault() {
        assertEquals(WebSocket.DEFAULT_MAX_MESSAGE_SIZE, ws.maxMessageSize());
    }

    @Test
    void theLimitCanBeRaisedOrLowered() {
        ws.maxMessageSize(16 * 1024 * 1024);
        assertEquals(16 * 1024 * 1024, ws.maxMessageSize());

        ws.maxMessageSize(0);
        assertEquals(0, ws.maxMessageSize());
    }

    @Test
    void aNegativeLimitIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> ws.maxMessageSize(-1));
        assertEquals(WebSocket.DEFAULT_MAX_MESSAGE_SIZE, ws.maxMessageSize());
    }

    @Test
    void aLimitPastWhatAnArrayHoldsIsLoweredToIt() {
        ws.maxMessageSize(Integer.MAX_VALUE);

        assertEquals(WebSocketFrameReader.MAX_PAYLOAD, ws.maxMessageSize());
    }

    /**
     * A limit raised by another thread while the session waits for the peer's next frame applies to that frame: the
     * limit is read once the frame's header arrived, not before the wait.
     */
    @Test
    void aLimitRaisedWhileTheSessionWaitsAppliesToTheNextFrame() throws Exception {
        var message = new byte[2 * 1024 * 1024];
        var wire = WebSocketFrameReaderTest.concat(
                WebSocketFrameReaderTest.header(true, WebSocketFrame.OP_BINARY, message.length),
                WebSocketFrameReaderTest.masked(message));
        var channel = new HeldChannel(wire);
        var received = new CompletableFuture<Integer>();
        var session = new WebSocketConnection(
                channel,
                Channels.newChannel(OutputStream.nullOutputStream()),
                () -> {},
                ByteBuffer.allocate(16 * 1024).flip(),
                new WebSocketHandler() {
                    @Override
                    public void onBinary(WebSocket socket, ByteBuffer data) {
                        received.complete(data.remaining());
                    }

                    @Override
                    public void onError(WebSocket socket, Throwable error) {
                        received.completeExceptionally(error);
                    }
                },
                new HttpRequestImpl(),
                null);
        Thread.ofVirtual().start(session::run);
        assertTrue(channel.waiting.await(5, SECONDS), "the session must wait for the peer's frame");

        session.maxMessageSize(4 * 1024 * 1024);
        channel.release.countDown();

        assertEquals(message.length, received.get(5, SECONDS));
    }

    /** Holds its first read until {@link #release}, then hands out {@code wire}, then EOF. */
    private static final class HeldChannel implements ReadableByteChannel {

        final CountDownLatch waiting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final byte[] wire;
        private int position;

        HeldChannel(byte[] wire) {
            this.wire = wire;
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            waiting.countDown();
            try {
                if (!release.await(10, SECONDS)) throw new IOException("never released");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
            if (position == wire.length) return -1;
            int n = Math.min(dst.remaining(), wire.length - position);
            dst.put(wire, position, n);
            position += n;
            return n;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // nothing to release
        }
    }
}
