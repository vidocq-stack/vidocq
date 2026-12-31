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
package io.vidocq.jakartaee.foy.internal.bridge;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.code_intelligence.jazzer.junit.FuzzTest;

import io.vidocq.jakartaee.foy.internal.http.TooManyParametersException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A query string or a form body: the only refusal is the parameter limit, and no input passes it. */
class ParametersFuzzTest {

    private static final int LIMIT = 16;

    @FuzzTest
    void decode(byte[] input) {
        var encoded = new String(input, StandardCharsets.ISO_8859_1);
        // A pair with a name counts, whether it decodes or not.
        long pairs = java.util.Arrays.stream(encoded.split("&")).filter(p -> !p.isEmpty() && p.charAt(0) != '=').count();
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        boolean refused = false;
        try {
            HttpServletRequestImpl.decodeInto(parameters, encoded, StandardCharsets.UTF_8,
                    new HttpServletRequestImpl.ParameterCount(LIMIT, 0));
        } catch (TooManyParametersException _) {
            refused = true;
        }
        assertEquals(pairs > LIMIT, refused);
        assertTrue(parameters.values().stream().mapToInt(List::size).sum() <= LIMIT);
    }
}
