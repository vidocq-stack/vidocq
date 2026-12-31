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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;

import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.websocket.CloseCodes;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;

import org.junit.jupiter.api.Test;

/**
 * What the session does with an {@link Error} of its handler. A failed assertion, a recursion too deep or a class that
 * does not link are failures of the application: they end the session with 1011 and reach {@code onError}, as an
 * exception does. An error of the virtual machine, such as running out of memory, is not the application's to report:
 * it goes on, and the session is still closed.
 */
class WebSocketHandlerErrorTest {

    @Test
    void aFailedAssertionIsReportedWith1011() {
        var handler = new Failing(() -> {
            throw new AssertionError("handler-assertion");
        });

        session(handler).run();

        assertEquals(CloseCodes.INTERNAL_ERROR, handler.code);
        assertEquals("handler error", handler.reason);
        assertEquals("handler-assertion", handler.error.getMessage());
    }

    @Test
    void aRecursionTooDeepIsReportedWith1011() {
        var handler = new Failing(() -> {
            throw new StackOverflowError("handler-recursion");
        });

        session(handler).run();

        assertEquals(CloseCodes.INTERNAL_ERROR, handler.code);
        assertEquals("handler-recursion", handler.error.getMessage());
    }

    @Test
    void aClassThatDoesNotLinkIsReportedWith1011() {
        var handler = new Failing(() -> {
            throw new NoClassDefFoundError("handler-link");
        });

        session(handler).run();

        assertEquals(CloseCodes.INTERNAL_ERROR, handler.code);
        assertEquals("handler-link", handler.error.getMessage());
    }

    @Test
    void anOnErrorThatFailsDoesNotKeepTheSessionOpen() {
        var handler =
                new Failing(() -> {
                    throw new IllegalStateException("handler-failure");
                }) {
                    @Override
                    public void onError(WebSocket ws, Throwable failure) {
                        super.onError(ws, failure);
                        throw new AssertionError("onError-assertion");
                    }
                };

        session(handler).run();

        assertEquals(CloseCodes.INTERNAL_ERROR, handler.code, "onClose still reports the session's end");
        assertEquals("handler-failure", handler.error.getMessage());
    }

    @Test
    void anErrorOfTheMachineGoesOnAndTheSessionIsClosed() {
        var outOfMemory = new OutOfMemoryError("handler-memory");
        var handler = new Failing(() -> {
            throw outOfMemory;
        });

        var session = session(handler);

        var escaped = assertThrows(OutOfMemoryError.class, session::run);

        assertSame(outOfMemory, escaped);
        assertEquals(1, handler.closes, "onClose was called, once");
    }

    private static WebSocketConnection session(WebSocketHandler handler) {
        byte[] text = "boom".getBytes(StandardCharsets.UTF_8);
        byte[] wire = WebSocketFrameReaderTest.concat(
                WebSocketFrameReaderTest.header(true, WebSocketFrame.OP_TEXT, text.length),
                WebSocketFrameReaderTest.masked(text));
        return new WebSocketConnection(
                Channels.newChannel(new ByteArrayInputStream(wire)),
                Channels.newChannel(new ByteArrayOutputStream()),
                () -> {},
                ByteBuffer.allocate(16 * 1024).flip(),
                handler,
                new HttpRequestImpl(),
                null);
    }

    /** Fails every text message by running {@code failure}, and records what the session reports. */
    private static class Failing implements WebSocketHandler {

        private final Runnable failure;
        int code = -1;
        int closes;
        String reason;
        Throwable error;

        Failing(Runnable failure) {
            this.failure = failure;
        }

        @Override
        public void onText(WebSocket ws, String message) {
            failure.run();
        }

        @Override
        public void onError(WebSocket ws, Throwable failed) {
            error = failed;
        }

        @Override
        public void onClose(WebSocket ws, int closeCode, String closeReason) {
            closes++;
            code = closeCode;
            reason = closeReason;
        }
    }
}
