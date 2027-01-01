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
package io.vidocq.microprofile.humboldt.exporter.otlp.http.internal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A header the HTTP client would refuse is refused when the exporter is built, with a message that quotes no value:
 * it is typically {@code Authorization=Bearer ...}, and the client's own message quotes the text it refuses.
 */
class OtlpHttpSenderHeaderTest {

    private static final String SECRET = "s3cr3tvalue";

    @Test
    void a_header_the_client_accepts_is_kept() {
        assertDoesNotThrow(() -> OtlpHttpSender.builder()
                .addHeader("Authorization", "Bearer " + SECRET)
                .addHeader("x-team", "core\tops")
                .addHeader("x-latin", "café"));
    }

    @Test
    void a_value_with_a_control_or_a_non_latin_1_character_is_refused_without_being_quoted() {
        for (String value : new String[] {"Bearer " + SECRET + "​", SECRET + "\r\nX-Other: 1", SECRET + "\u0000",
                SECRET + "\u007f"}) {
            var builder = OtlpHttpSender.builder();
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> builder.addHeader("Authorization", value));
            assertFalse(e.getMessage().contains(SECRET), e.getMessage());
            assertTrue(e.getMessage().contains("Authorization"), "the name of a valid header is named");
        }
    }

    @Test
    void a_name_that_is_no_token_is_refused_without_being_quoted() {
        // "Authorization: Bearer <secret>=" written with the colon form: the credential falls before the first '='
        for (String name : new String[] {"Authorization: Bearer " + SECRET, SECRET + " x", "", "a​b", "a(b"}) {
            var builder = OtlpHttpSender.builder();
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> builder.addHeader(name, "v"));
            assertFalse(e.getMessage().contains(SECRET), e.getMessage());
        }
    }

    @Test
    void a_header_the_client_reserves_is_refused() {
        for (String name : new String[] {"Host", "connection", "Content-Length", "expect", "UPGRADE"}) {
            var builder = OtlpHttpSender.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.addHeader(name, "v"));
        }
    }
}
