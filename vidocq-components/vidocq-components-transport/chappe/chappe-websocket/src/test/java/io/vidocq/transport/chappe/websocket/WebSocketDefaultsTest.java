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
package io.vidocq.transport.chappe.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;

/**
 * The message limit an implementation of {@link WebSocket} written before it gets: the default, which it cannot
 * change (BUG-20261203-20).
 */
class WebSocketDefaultsTest {

    private final WebSocket older = new OlderWebSocket();

    @Test
    void anImplementationWithoutALimitOfItsOwnReportsTheDefault() {
        assertEquals(1024 * 1024, older.maxMessageSize());
    }

    @Test
    void anImplementationWithoutAnIdleTimeoutOfItsOwnReportsTheDefaultAndRefusesToChangeIt() {
        assertEquals(java.time.Duration.ofSeconds(60), older.idleTimeout());
        var oneSecond = java.time.Duration.ofSeconds(1);
        assertThrows(UnsupportedOperationException.class, () -> older.idleTimeout(oneSecond));
    }

    @Test
    void anImplementationWithoutALimitOfItsOwnRefusesToChangeIt() {
        assertThrows(UnsupportedOperationException.class, () -> older.maxMessageSize(10));
    }

    /** A {@link WebSocket} that implements only the abstract methods. */
    private static final class OlderWebSocket implements WebSocket {

        @Override
        public void sendText(String message) {
            // not used
        }

        @Override
        public void sendBinary(ByteBuffer payload) {
            // not used
        }

        @Override
        public void sendPing(ByteBuffer payload) {
            // not used
        }

        @Override
        public void sendPong(ByteBuffer payload) {
            // not used
        }

        @Override
        public void close(int code, String reason) {
            // not used
        }

        @Override
        public boolean sendClose(int code, String reason) {
            return false;
        }

        @Override
        public void abort() {
            // not used
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public InetSocketAddress remoteAddress() {
            return null;
        }

        @Override
        public boolean isSecure() {
            return false;
        }

        @Override
        public String subprotocol() {
            return null;
        }

        @Override
        public Object attribute(String key) {
            return null;
        }

        @Override
        public WebSocket attribute(String key, Object value) {
            return this;
        }
    }
}
