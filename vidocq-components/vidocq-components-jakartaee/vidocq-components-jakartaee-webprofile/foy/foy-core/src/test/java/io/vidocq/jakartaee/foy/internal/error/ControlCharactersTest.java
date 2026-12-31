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
package io.vidocq.jakartaee.foy.internal.error;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class ControlCharactersTest {

    @Test
    void controlCharactersBecomeUnicodeEscapes() {
        assertEquals("a\\u000d\\u000ab\\u0000c\\u0009d\\u007fe\\u0085f",
                ControlCharacters.escape("a\r\nb\u0000c\td\u007fe\u0085f"));
    }

    @Test
    void lineAndParagraphSeparatorsAreEscaped() {
        assertEquals("a\\u2028b\\u2029c", ControlCharacters.escape("a b c"));
    }

    @Test
    void aBackslashIsDoubledSoALiteralEscapeStaysDistinct() {
        // The text holds a backslash followed by "u000d", not a CR.
        assertEquals("x\\\\u000d", ControlCharacters.escape("x\\u000d"));
        assertEquals("x\\u000d", ControlCharacters.escape("x\r"));
    }

    @Test
    void aPrintableTextIsReturnedAsIs() {
        String text = "utf-8; é ü € \"quoted\" /path";
        assertSame(text, ControlCharacters.escape(text));
    }

    @Test
    void nullStaysNull() {
        assertNull(ControlCharacters.escape(null));
    }
}
