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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The path every mapping and every security constraint matches on: what canonicalization accepts holds no dot
 * segment, no repeated slash, no backslash and no control character, and normalizing it again changes nothing.
 */
class RequestPathsFuzzTest {

    @FuzzTest
    void canonicalize(byte[] input) {
        var raw = new String(input, java.nio.charset.StandardCharsets.ISO_8859_1);

        String inContext = RequestPaths.stripContextPath(raw, "/app");
        if (inContext != null) assertTrue(inContext.startsWith("/") || raw.isEmpty(), inContext);

        String path = RequestPaths.canonicalize(raw);

        if (path == null) return;
        assertTrue(path.startsWith("/"), path);
        assertFalse(path.contains("//"), path);
        assertFalse(path.contains("\\"), path);
        assertFalse(path.chars().anyMatch(c -> c < 0x20 || c == 0x7f), path);
        for (String segment : path.split("/", -1)) {
            assertFalse(segment.equals(".") || segment.equals(".."), path);
        }
        assertEquals(path, RequestPaths.normalize(path));
    }
}
