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
package io.vidocq.foy.internal.bridge;

import io.vidocq.chappe.api.ConnectionUpgrade;
import io.vidocq.chappe.api.Headers;
import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.StatusCode;
import io.vidocq.chappe.api.Takeover;
import io.vidocq.chappe.websocket.WebSocketHandler;
import io.vidocq.chappe.websocket.WebSocketUpgrade;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * What the bridge hands to chappe for a servlet request: an ordinary response is wrapped, so that its release hands
 * the request body back (BUG-20261216-03); a {@link Takeover} never is, whatever its protocol, because chappe
 * recognises it by its type and a wrapper made it a plain response: the connection would not be handed over
 * (BUG-20261213-11).
 */
class HandBackTakeoverTest {

    /** A takeover of a protocol the bridge knows nothing about. */
    private record ForeignTakeover() implements Takeover {
        @Override
        public StatusCode status() {
            return StatusCode.SWITCHING_PROTOCOLS;
        }

        @Override
        public Headers headers() {
            return Headers.empty();
        }

        @Override
        public Takeover withHeaders(Headers headers) {
            return this;
        }
    }

    @Test
    void aTakeoverOfAnyProtocolIsNeverWrapped() {
        Response takeover = new ForeignTakeover();

        assertSame(takeover, ChappeServletBridge.handBack(takeover, List.of()));
    }

    @Test
    void theUpgradesOfTheBridgeAreNeverWrapped() {
        Response upgrade = new ConnectionUpgrade(StatusCode.SWITCHING_PROTOCOLS, Headers.empty(), _ -> {});
        Response webSocket = WebSocketUpgrade.of(new WebSocketHandler() {});

        assertSame(upgrade, ChappeServletBridge.handBack(upgrade, List.of()));
        assertSame(webSocket, ChappeServletBridge.handBack(webSocket, List.of()));
    }

    @Test
    void anOrdinaryResponseIsWrapped() {
        Response plain = Response.ok("hello");

        Response handedBack = ChappeServletBridge.handBack(plain, List.of());

        assertNotSame(plain, handedBack);
        assertInstanceOf(InputHandBackResponse.class, handedBack);
    }
}
