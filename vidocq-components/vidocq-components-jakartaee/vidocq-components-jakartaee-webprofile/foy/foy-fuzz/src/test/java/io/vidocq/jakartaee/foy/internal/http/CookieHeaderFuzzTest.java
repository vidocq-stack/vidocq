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
package io.vidocq.jakartaee.foy.internal.http;

import com.code_intelligence.jazzer.junit.FuzzTest;

import static org.junit.jupiter.api.Assertions.assertFalse;

/** The {@code Cookie} header of a request: whatever a client sends, it parses and names no cookie with nothing. */
class CookieHeaderFuzzTest {

    @FuzzTest
    void parse(byte[] input) {
        // A header reaches the container as ISO-8859-1 text.
        var header = new String(input, java.nio.charset.StandardCharsets.ISO_8859_1);

        for (var cookie : CookieCodec.parseCookieHeader(header)) {
            assertFalse(cookie.getName().isEmpty());
        }
    }
}
