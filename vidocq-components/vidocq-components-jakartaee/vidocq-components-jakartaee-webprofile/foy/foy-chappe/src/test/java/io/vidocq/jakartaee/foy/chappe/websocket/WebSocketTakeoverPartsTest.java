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
package io.vidocq.jakartaee.foy.chappe.websocket;

import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketListener;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketPeer;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketUpgradeHandler;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Messages in parts go through the takeover both ways, and a message over the limit keeps its code. */
class WebSocketTakeoverPartsTest {

    private final List<String> heard = new ArrayList<>();
    private final Socket socket = new Socket();
    private final WebSocketTakeover takeover =
            new WebSocketTakeover(new Handler(), new VidocqServletContext("/"), getClass().getClassLoader());

    @Test
    void theListenerSaysWhetherItTakesParts() throws IOException {
        assertFalse(takeover.takesParts(socket, true), "no listener yet");
        takeover.onOpen(socket, null);

        assertTrue(takeover.takesParts(socket, true));
        assertFalse(takeover.takesParts(socket, false));
    }

    @Test
    void thePartsReachTheListener() throws IOException {
        takeover.onOpen(socket, null);

        takeover.onTextPart(socket, "a", false);
        takeover.onBinaryPart(socket, bytes("b"), true);

        assertEquals(List.of("text a|false", "binary b|true"), heard);
    }

    @Test
    void thePartsOfTheListenerReachTheSocket() throws IOException {
        takeover.onOpen(socket, null);

        socket.peer.sendTextPart("a", false);
        socket.peer.sendBinaryPart(bytes("b"), true);

        assertEquals(List.of("text a|false", "binary b|true"), socket.sent);
    }

    /** The endpoint hears the same code whether Chappe or its own limit refuses the message: the TCK asks for 1009. */
    @Test
    void aMessageOverTheLimitKeepsItsCode() throws IOException {
        takeover.onOpen(socket, null);

        takeover.onError(socket, new IOException("too long"));
        takeover.onClose(socket, 1009, "Message of at least 5 bytes > max 4");

        assertEquals(List.of("error too long", "close 1009 Message of at least 5 bytes > max 4"), heard);
    }

    private static ByteBuffer bytes(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
    }

    private final class Handler implements WebSocketUpgradeHandler {
        @Override
        public String subprotocol() {
            return null;
        }

        @Override
        public WebSocketListener listener() {
            return new Listener();
        }

        @Override
        public void destroy() {
            // nothing to release
        }
    }

    private final class Listener implements WebSocketListener {
        @Override
        public void onOpen(WebSocketPeer peer) {
            socket.peer = peer;
        }

        @Override
        public boolean takesParts(boolean text) {
            return text;
        }

        @Override
        public void onTextPart(String part, boolean last) {
            heard.add("text " + part + "|" + last);
        }

        @Override
        public void onBinaryPart(ByteBuffer part, boolean last) {
            heard.add("binary " + StandardCharsets.UTF_8.decode(part) + "|" + last);
        }

        @Override
        public void onError(Throwable error) {
            heard.add("error " + error.getMessage());
        }

        @Override
        public void onClose(int code, String reason) {
            heard.add("close " + code + " " + reason);
        }
    }

    /** Records the parts it is given to send. */
    private static final class Socket implements WebSocket {
        private final List<String> sent = new ArrayList<>();
        private WebSocketPeer peer;

        @Override public void sendTextPart(String part, boolean last) { sent.add("text " + part + "|" + last); }
        @Override public void sendBinaryPart(ByteBuffer part, boolean last) {
            sent.add("binary " + StandardCharsets.UTF_8.decode(part) + "|" + last);
        }
        @Override public void close(int code, String reason) { /* accepted */ }
        @Override public boolean sendClose(int code, String reason) { return true; }
        @Override public void abort() { /* nothing to cut */ }
        @Override public boolean isOpen() { return true; }
        @Override public void sendText(String message) { /* nothing is sent */ }
        @Override public void sendBinary(ByteBuffer payload) { /* nothing is sent */ }
        @Override public void sendPing(ByteBuffer payload) { /* nothing is sent */ }
        @Override public void sendPong(ByteBuffer payload) { /* nothing is sent */ }
        @Override public InetSocketAddress remoteAddress() { return null; }
        @Override public boolean isSecure() { return false; }
        @Override public String subprotocol() { return null; }
        @Override public Object attribute(String key) { return null; }
        @Override public WebSocket attribute(String key, Object value) { return this; }
    }
}
