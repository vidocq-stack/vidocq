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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What a {@code ws} URI says of the server, and what it must not say in a message. */
class ClientOriginTest {

    @ParameterizedTest
    @CsvSource({
        "ws://example.org/a, false, example.org, 80, example.org",
        "WS://example.org:80, false, example.org, 80, example.org",
        "ws://example.org:443, false, example.org, 443, example.org:443",
        "wss://example.org/a, true, example.org, 443, example.org",
        "wss://example.org:8443, true, example.org, 8443, example.org:8443",
        "ws://[::1]/a, false, ::1, 80, [::1]",
        "ws://[::1]:8080/a, false, ::1, 8080, [::1]:8080"
    })
    void theOriginOfAnUri(String uri, boolean secure, String host, int port, String hostHeader) {
        var origin = ClientOrigin.of(URI.create(uri));

        assertEquals(new ClientOrigin(secure, host, port), origin);
        assertEquals(hostHeader, origin.hostHeader());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://secret.example.org/",
                "/secret",
                "ws:secret",
                "ws:///secret",
                "ws://secret_host/",
                "ws://secret.example.org/#part",
                "ws://secret.example.org:0/",
                "ws://secret.example.org:70000/"
            })
    void anUriNobodyCanConnectToIsRefusedWithoutBeingQuoted(String uri) {
        var parsed = URI.create(uri);

        var refused = assertThrows(IllegalArgumentException.class, () -> ClientOrigin.of(parsed));

        assertFalse(refused.getMessage().contains("secret"), refused.getMessage());
    }

    @Test
    void theOriginNamesNeitherUserInfoNorPathNorQuery() {
        assertEquals(
                "wss://example.org:443",
                ClientOrigin.of(URI.create("wss://user:pass@example.org/room/42?token=x"))
                        .toString());
    }
}
