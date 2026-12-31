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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import io.vidocq.transport.chappe.api.Filter;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.transport.chappe.websocket.WebSocketRoutes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A WebSocket route behind a header filter is still a WebSocket: the header reaches the {@code 101}, and the frames
 * that follow reach the handler instead of being read as an HTTP request.
 */
class WebSocketBehindHeaderFilterTest {

    private static final int TEXT = 0x1;

    private Server server;

    @BeforeEach
    void setUp() {
        var router = Router.builder()
                .filter(Filter.addHeader("X-Frame-Options", "DENY"))
                .add(WebSocketRoutes.webSocket("/echo", new WebSocketHandler() {
                    @Override
                    public void onText(WebSocket ws, String message) throws Exception {
                        ws.sendText(message);
                    }
                }))
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void theFilteredUpgradeHandsTheConnectionToTheWebSocket() throws Exception {
        try (var peer = RawWebSocket.open(server.port(), "/echo", Map.of(), 0)) {
            assertEquals(101, peer.status());
            assertEquals("DENY", peer.header("X-Frame-Options"));

            peer.sendMasked(TEXT, "ping".getBytes(StandardCharsets.UTF_8));
            var frame = peer.readFrame();

            assertEquals(TEXT, frame.opcode());
            assertArrayEquals("ping".getBytes(StandardCharsets.UTF_8), frame.payload());
        }
    }
}
