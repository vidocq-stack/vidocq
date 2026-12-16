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
package io.vidocq.runtime.spi.report;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The characters no text written on one line of a log or of a line-based file may hold. */
class LineTextTest {

    @Test
    void controlsFormatCharactersAndUnicodeSeparatorsAreUnsafe() {
        for (int codePoint : List.of(0x0A, 0x0D, 0x1B, 0x7F, 0x85, 0x9B, 0x200B, 0x202E, 0x2066, 0xFEFF, 0x2028,
                0x2029)) {
            assertTrue(LineText.unsafe(codePoint), Integer.toHexString(codePoint));
        }
        for (int codePoint : List.of((int) 'a', (int) ' ', (int) '"', 0xE9, 0x4E2D, 0x1F600)) {
            assertFalse(LineText.unsafe(codePoint), Integer.toHexString(codePoint));
        }
    }

    @Test
    void aTextIsSafeWhenItHoldsNoUnsafeCharacter() {
        assertTrue(LineText.safe("config override \"jdbc/orders\".url é"));
        assertFalse(LineText.safe("a\u0085b"));
        assertFalse(LineText.safe("a\u2028b"));
    }

    @Test
    void eachUnsafeCharacterIsReplacedByAQuestionMark() {
        String safe = "nothing to replace \uD83D\uDE00";

        assertSame(safe, LineText.replaceUnsafe(safe));
        assertEquals("a?b?c?d?e\uD83D\uDE00", LineText.replaceUnsafe("a\u0085b\u2029c\u202Ed\re\uD83D\uDE00"));
    }
}
