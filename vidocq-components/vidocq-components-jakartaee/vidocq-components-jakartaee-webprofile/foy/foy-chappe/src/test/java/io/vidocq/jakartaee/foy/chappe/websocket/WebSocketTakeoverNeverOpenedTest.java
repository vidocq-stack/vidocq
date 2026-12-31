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

import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketListener;
import io.vidocq.jakartaee.foy.spi.websocket.WebSocketUpgradeHandler;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A handler whose 101 could not be written is destroyed, once, and its listener hears nothing. */
class WebSocketTakeoverNeverOpenedTest {

    private final List<String> calls = new ArrayList<>();
    private boolean destroyFails;

    @Test
    void aHandlerWhoseHandshakeWasNotWrittenIsDestroyed() {
        var takeover = new WebSocketTakeover(new Handler(), new VidocqServletContext("/"), getClass().getClassLoader());

        takeover.onHandshakeFailed(new IOException("reset"));
        takeover.onHandshakeFailed(new IOException("again"));

        assertEquals(List.of("destroy"), calls);
    }

    @Test
    void aFailingDestroyIsNotThrownAtTheTransport() {
        destroyFails = true;
        new WebSocketTakeover(new Handler(), null, getClass().getClassLoader())
                .onHandshakeFailed(new IOException("reset"));

        assertEquals(List.of("destroy"), calls);
    }

    private final class Handler implements WebSocketUpgradeHandler {
        @Override
        public String subprotocol() {
            return null;
        }

        @Override
        public WebSocketListener listener() {
            calls.add("listener");
            return new WebSocketListener() { };
        }

        @Override
        public void destroy() {
            calls.add("destroy");
            if (destroyFails) {
                throw new IllegalStateException("destroy");
            }
        }
    }
}
