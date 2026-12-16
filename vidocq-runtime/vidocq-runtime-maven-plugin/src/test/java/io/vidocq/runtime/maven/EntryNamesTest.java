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
package io.vidocq.runtime.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The directories of a dependency jar turned into package names, and its names quoted in the build log. */
class EntryNamesTest {

    static final String ESC = Character.toString(0x1b);
    static final String NEXT_LINE = Character.toString(0x85);
    static final String RIGHT_TO_LEFT_OVERRIDE = Character.toString(0x202e);

    @ParameterizedTest
    @ValueSource(strings = {"com/acme", "com/acme/module", "com/acme/record", "com/acme/var", "com/acme/yield",
            "com/acme/$gen", "com/acmé/ünïcode", "a"})
    void aLegalDirectoryNamesItsPackage(String directory) {
        assertEquals(directory.replace('/', '.'), EntryNames.packageOfDirectory(directory));
    }

    @ParameterizedTest
    @ValueSource(strings = {"com/acme.v2", "com//acme", "com/acme/", "com/1acme", "com/acme/int", "com/acme/_",
            "com/acme/true", "com/acme/null", "com/ac-me", ""})
    void anIllegalDirectoryNamesNoPackage(String directory) {
        assertNull(EntryNames.packageOfDirectory(directory));
    }

    @Test
    void aDirectoryHoldingAControlOrFormatCharacterNamesNoPackage() {
        assertNull(EntryNames.packageOfDirectory("com/bad\nline"));
        assertNull(EntryNames.packageOfDirectory("com/bad" + ESC + "x"));
        assertNull(EntryNames.packageOfDirectory("com/bad" + NEXT_LINE + "x"));
        assertNull(EntryNames.packageOfDirectory("com/bad" + RIGHT_TO_LEFT_OVERRIDE + "x"));
    }

    @Test
    void quoteEscapesControlsSeparatorsAndBidiOverrides() {
        String quoted = EntryNames.quote("a\nb" + ESC + "c" + NEXT_LINE + "d" + RIGHT_TO_LEFT_OVERRIDE + "e"
                + Character.toString(0x2028) + "f\\g");

        assertEquals("a\\u000ab\\u001bc\\u0085d\\u202ee\\u2028f\\\\g", quoted);
    }

    @Test
    void quoteKeepsAPlainNameAsItIs() {
        assertEquals("com/acmé/frontend/", EntryNames.quote("com/acmé/frontend/"));
    }

    /** A supplementary format character, a tag character among them, is written as its two escaped halves. */
    @Test
    void quoteEscapesSupplementaryFormatCharacters() {
        String quoted = EntryNames.quote("a" + Character.toString(0xE0001) + "b" + Character.toString(0xE0041) + "c"
                + Character.toString(0x1D173) + "d");

        assertEquals("a\\udb40\\udc01b\\udb40\\udc41c\\ud834\\udd73d", quoted);
    }

    @Test
    void quoteEscapesUnpairedSurrogates() {
        assertEquals("a\\ud800b\\udc00c", EntryNames.quote("a" + (char) 0xD800 + "b" + (char) 0xDC00 + "c"));
    }

    @Test
    void quoteKeepsALegalSupplementaryCharacterReadable() {
        String boldA = Character.toString(0x1D400);

        assertEquals("com/" + boldA + "/", EntryNames.quote("com/" + boldA + "/"));
    }

    @Test
    void quoteCutsOnACodePointBoundary() {
        String emoji = Character.toString(0x1F600);
        String quoted = EntryNames.quote("x".repeat(EntryNames.MAX_QUOTED - 1) + emoji + "yz");

        assertEquals("x".repeat(EntryNames.MAX_QUOTED - 1) + emoji + "... (2 more characters)", quoted);
    }

    @Test
    void quoteCutsALongName() {
        String quoted = EntryNames.quote("x".repeat(EntryNames.MAX_QUOTED + 50));

        assertTrue(quoted.startsWith("x".repeat(EntryNames.MAX_QUOTED) + "... (50 more"), quoted);
    }
}
