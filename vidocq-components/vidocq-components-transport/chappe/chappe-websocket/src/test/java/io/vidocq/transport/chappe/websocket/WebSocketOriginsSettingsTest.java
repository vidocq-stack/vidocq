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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Optional;

import io.vidocq.transport.chappe.api.settings.ChappeSettings;

import org.junit.jupiter.api.Test;

/** The keys {@code websocket.allowed-origins} and {@code websocket.require-same-scheme}, which ServerSettings read before. */
class WebSocketOriginsSettingsTest {

    @Test
    void theOriginsOfTheWebSocketRoutesAreRead() {
        WebSocketOrigins origins =
                WebSocketOrigins.read(ChappeSettings.of(Map.of("websocket.allowed-origins", "https://shop.example")));
        assertTrue(origins.toString().contains("shop.example"), origins::toString);
        assertTrue(origins.requiresSameScheme());

        ChappeSettings invalidOrigins = prefixed(Map.of("vidocq.websocket.allowed-origins", "not an origin"));
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> WebSocketOrigins.read(invalidOrigins));
        assertTrue(e.getMessage().startsWith("vidocq.websocket.allowed-origins is invalid: "), e.getMessage());
    }

    @Test
    void theSchemeCheckIsOnUnlessSetToFalse() {
        assertTrue(WebSocketOrigins.read(ChappeSettings.of(Map.of("websocket.require-same-scheme", " TRUE ")))
                .requiresSameScheme());
        assertEquals(
                false,
                WebSocketOrigins.read(ChappeSettings.of(Map.of("websocket.require-same-scheme", "false")))
                        .requiresSameScheme());
        ChappeSettings notABoolean = ChappeSettings.of(Map.of("websocket.require-same-scheme", "yes"));
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> WebSocketOrigins.read(notABoolean));
        assertEquals("websocket.require-same-scheme is true or false, got 'yes'", e.getMessage());
        // ASCII padding is dropped, a Unicode space is not: as ServerSettings read it, and the Jakarta WebSocket
        // extension reads it.
        ChappeSettings unicodePadding = ChappeSettings.of(Map.of("websocket.require-same-scheme", "\u2003true"));
        assertThrows(IllegalArgumentException.class, () -> WebSocketOrigins.read(unicodePadding));
    }

    @Test
    void theSchemeCheckIsOnWhenUnsetAndOffWhenSetToFalse() {
        WebSocketOrigins unset = WebSocketOrigins.read(ChappeSettings.of(Map.of()));
        assertTrue(unset.requiresSameScheme());
        assertFalse(unset.allows("http://a:8443", "a:8443", true));

        WebSocketOrigins off =
                WebSocketOrigins.read(ChappeSettings.of(Map.of("websocket.require-same-scheme", "false")));
        assertFalse(off.requiresSameScheme());
        assertTrue(off.allows("http://a:8443", "a:8443", true));
    }

    /** Settings written under {@code vidocq.}, as the runtime names them. */
    private static ChappeSettings prefixed(Map<String, String> data) {
        return new ChappeSettings() {
            @Override
            public Optional<String> value(String key) {
                return Optional.ofNullable(data.get("vidocq." + key));
            }

            @Override
            public String name(String key) {
                return "vidocq." + key;
            }
        };
    }
}
