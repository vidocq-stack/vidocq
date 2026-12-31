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
package io.vidocq.jakartaee.foy.internal.container;

import com.code_intelligence.jazzer.junit.FuzzTest;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code Range} header of a static resource: ignored, unsatisfiable, or a span within the resource. */
class RangeHeaderFuzzTest {

    @FuzzTest
    void parse(byte[] input) {
        var header = new String(input, java.nio.charset.StandardCharsets.ISO_8859_1);
        for (long length : new long[] {0, 1, 100, Long.MAX_VALUE}) {
            var range = DefaultServlet.parseRange(header, length);
            if (range.isSpan()) {
                assertTrue(range.first() <= range.last() && range.last() < length, header + " " + range);
            } else {
                assertTrue(range.equals(DefaultServlet.ByteRange.IGNORED)
                        || range.equals(DefaultServlet.ByteRange.UNSATISFIABLE), header + " " + range);
            }
        }
    }
}
