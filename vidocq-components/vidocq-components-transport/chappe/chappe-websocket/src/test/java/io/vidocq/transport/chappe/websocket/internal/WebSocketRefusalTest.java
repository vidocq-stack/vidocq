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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.websocket.CloseCodes;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;

import org.junit.jupiter.api.Test;

/**
 * What the connection refuses of its peer, and what {@code onClose} then reports: the code and reason of this side's
 * Close (BUG-20261210-74), where it reported 1005 as if the peer had closed without a code. The peer's pings are
 * answered up to an allowance, past which the session ends with 1008 (BUG-20261210-73).
 */
class WebSocketRefusalTest {

    /** More pings than the allowance and what it gets back while they are read, on any machine. */
    private static final int FLOOD = 20 * WebSocketConnection.PING_BURST;

    @Test
    void aPingFloodEndsTheSessionWith1008() {
        var wire = new ByteArrayOutputStream();
        byte[] ping = WebSocketFrameReaderTest.header(true, WebSocketFrame.OP_PING, 0);
        for (int i = 0; i < FLOOD; i++) wire.writeBytes(ping);
        var out = new ByteArrayOutputStream();
        var handler = new Recorder();

        session(wire.toByteArray(), Channels.newChannel(out), handler).run();

        assertEquals(CloseCodes.POLICY_VIOLATION, handler.code);
        assertEquals("Too many pings", handler.reason);
        assertInstanceOf(WebSocketProtocolException.class, handler.error);
        int answered = handler.pings.get();
        assertTrue(
                answered >= WebSocketConnection.PING_BURST && answered < FLOOD,
                answered + " pings answered, the allowance is " + WebSocketConnection.PING_BURST);
        assertTrue(endsWithClose(out.toByteArray(), CloseCodes.POLICY_VIOLATION), "a Close frame with 1008 went out");
    }

    @Test
    void pingsWithinTheAllowanceAreAllAnswered() {
        var wire = new ByteArrayOutputStream();
        byte[] ping = WebSocketFrameReaderTest.header(true, WebSocketFrame.OP_PING, 0);
        for (int i = 0; i < WebSocketConnection.PING_BURST; i++) wire.writeBytes(ping);
        var handler = new Recorder();

        session(wire.toByteArray(), Channels.newChannel(new ByteArrayOutputStream()), handler)
                .run();

        assertEquals(WebSocketConnection.PING_BURST, handler.pings.get());
        assertEquals(CloseCodes.ABNORMAL_CLOSURE, handler.code, "the peer's end of stream, nothing refused");
    }

    @Test
    void aMessageTooBigIsReportedWithTheRefusalsCode() {
        byte[] wire = WebSocketFrameReaderTest.header(
                true, WebSocketFrame.OP_BINARY, WebSocket.DEFAULT_MAX_MESSAGE_SIZE + 1L);
        var out = new ByteArrayOutputStream();
        var handler = new Recorder();

        session(wire, Channels.newChannel(out), handler).run();

        assertEquals(CloseCodes.MESSAGE_TOO_BIG, handler.code);
        assertEquals(handler.error.getMessage(), handler.reason);
        assertTrue(endsWithClose(out.toByteArray(), CloseCodes.MESSAGE_TOO_BIG), "a Close frame with 1009 went out");
    }

    @Test
    void aHandlerThatFailsIsReportedWith1011() {
        byte[] text = "boom".getBytes(StandardCharsets.UTF_8);
        byte[] wire = WebSocketFrameReaderTest.concat(
                WebSocketFrameReaderTest.header(true, WebSocketFrame.OP_TEXT, text.length),
                WebSocketFrameReaderTest.masked(text));
        var handler = new Recorder() {
            @Override
            public void onText(WebSocket ws, String message) {
                throw new IllegalStateException(message);
            }
        };

        session(wire, Channels.newChannel(new ByteArrayOutputStream()), handler).run();

        assertEquals(CloseCodes.INTERNAL_ERROR, handler.code);
        assertEquals("handler error", handler.reason);
    }

    @Test
    void aRefusalThatCannotBeWrittenIsAnAbnormalClosure() {
        byte[] wire = WebSocketFrameReaderTest.header(
                true, WebSocketFrame.OP_BINARY, WebSocket.DEFAULT_MAX_MESSAGE_SIZE + 1L);
        WritableByteChannel broken = new WritableByteChannel() {
            @Override
            public int write(ByteBuffer src) throws IOException {
                throw new IOException("connection reset");
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        var handler = new Recorder();

        session(wire, broken, handler).run();

        assertEquals(CloseCodes.ABNORMAL_CLOSURE, handler.code);
    }

    private static WebSocketConnection session(byte[] wire, WritableByteChannel out, WebSocketHandler handler) {
        return new WebSocketConnection(
                Channels.newChannel(new ByteArrayInputStream(wire)),
                out,
                () -> {},
                ByteBuffer.allocate(16 * 1024).flip(),
                handler,
                new HttpRequestImpl(),
                null);
    }

    /** Whether {@code written} ends with a Close frame of the server with {@code code}, and a reason. */
    private static boolean endsWithClose(byte[] written, int code) {
        for (int at = written.length - 4; at >= 0; at--) {
            int length = written[at + 1] & 0x7F;
            if ((written[at] & 0xFF) == 0x88
                    && at + 2 + length == written.length
                    && ((written[at + 2] & 0xFF) << 8 | (written[at + 3] & 0xFF)) == code) {
                return true;
            }
        }
        return false;
    }

    /** Records the pings, the error and the end of the session, on the thread that runs it: the test's own. */
    private static class Recorder implements WebSocketHandler {

        final AtomicInteger pings = new AtomicInteger();
        int code = -1;
        String reason;
        Throwable error;

        @Override
        public void onPing(WebSocket ws, ByteBuffer payload) {
            pings.incrementAndGet();
        }

        @Override
        public void onError(WebSocket ws, Throwable failure) {
            error = failure;
        }

        @Override
        public void onClose(WebSocket ws, int closeCode, String closeReason) {
            code = closeCode;
            reason = closeReason;
        }
    }
}
