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
package io.vidocq.runtime.extensions.essentials.migration.vdsmlt;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The name of a script gives its version and description; its text gives a checksum that survives a checkout. */
class ScriptTest {

    @Test
    void aVersionAndADescriptionComeFromTheFileName() {
        Script script = Script.parse("V1__init.sql", "SELECT 1").orElseThrow();

        assertEquals("1", script.version());
        assertEquals("init", script.description());
        assertEquals("V1__init.sql", script.path());
        assertEquals("SELECT 1", script.text());
    }

    @Test
    void anUnderscoreInAVersionIsADotAndInADescriptionASpace() {
        Script script = Script.parse("V2_1__add_price_column.sql", "").orElseThrow();

        assertEquals("2.1", script.version());
        assertEquals("add price column", script.description());
    }

    @Test
    void aSubFolderStaysInThePath() {
        Script script = Script.parse("v1/V3__x.sql", "").orElseThrow();

        assertEquals("v1/V3__x.sql", script.path());
        assertEquals("3", script.version());
        assertEquals("x", script.description());
    }

    @Test
    void aFileThatIsNotSqlIsIgnored() {
        assertTrue(Script.parse("README.md", "# notes").isEmpty());
        assertTrue(Script.parse("v1/V1__init.sql.bak", "").isEmpty());
    }

    @Test
    void aSqlFileWithAnotherNameStopsTheStartNamingIt() {
        for (String name : List.of("V1_init.sql", "init.sql", "V__init.sql", "V1__.sql", "VX__init.sql",
                "R__views.sql", "U1__undo.sql", "v1__init.sql", "V1.__init.sql", "db/V1.2.__x.sql")) {
            var e = assertThrows(IllegalArgumentException.class, () -> Script.parse(name, ""), name);
            assertTrue(e.getMessage().contains(name), e.getMessage());
            assertTrue(e.getMessage().contains("V<version>__<description>.sql"), e.getMessage());
        }
    }

    @Test
    void aVersionOrDescriptionTooLongForTheHistoryStopsTheStartNamingTheFile() {
        String longVersion = "V" + "1.".repeat(30) + "1__x.sql";
        String longDescription = "V1__" + "d".repeat(201) + ".sql";

        var version = assertThrows(IllegalArgumentException.class, () -> Script.parse(longVersion, ""));
        var description = assertThrows(IllegalArgumentException.class, () -> Script.parse(longDescription, ""));

        assertTrue(version.getMessage().contains(longVersion), version.getMessage());
        assertTrue(description.getMessage().contains(longDescription), description.getMessage());
    }

    @Test
    void versionsCompareNumericallyPartByPart() {
        List<String> sorted = new ArrayList<>(List.of("2", "1.10", "1", "1.1", "1.2", "10", "1.0.1"));
        sorted.sort(Script.VERSION_ORDER);

        assertEquals(List.of("1", "1.0.1", "1.1", "1.2", "1.10", "2", "10"), sorted);
    }

    @Test
    void missingPartsAreZeroAndLeadingZerosDoNotCount() {
        assertEquals(0, Script.VERSION_ORDER.compare("1", "1.0"));
        assertEquals(0, Script.VERSION_ORDER.compare("1.0.0", "1"));
        assertEquals(0, Script.VERSION_ORDER.compare("01", "1"));
        assertTrue(Script.VERSION_ORDER.compare("1", "1.1") < 0);
        assertTrue(Script.VERSION_ORDER.compare("1.1", "1") > 0);
        assertTrue(Script.VERSION_ORDER.compare("99999999999999999999", "99999999999999999998") > 0);
    }

    @Test
    void theChecksumIsSha256InLowercaseHex() {
        String checksum = script("a\nb").checksum();

        assertEquals(64, checksum.length());
        assertTrue(checksum.matches("[0-9a-f]{64}"), checksum);
        // printf 'a\nb' | shasum -a 256
        assertEquals("7e18f737311b2dc3b2f269dd78396b0351f14fb66efa879f768cb23181883c78", checksum);
    }

    @Test
    void aLineEndingOrABomDoesNotChangeTheChecksum() {
        String lf = script("a\nb").checksum();

        assertEquals(lf, script("a\r\nb").checksum(), "CRLF");
        assertEquals(lf, script("a\rb").checksum(), "CR");
        assertEquals(lf, script("﻿a\nb").checksum(), "BOM");
        assertEquals(lf, script("﻿a\r\nb").checksum(), "BOM and CRLF");
    }

    @Test
    void aChangedTextChangesTheChecksum() {
        assertNotEquals(script("a\nb").checksum(), script("a\nc").checksum());
        assertNotEquals(script("a\nb").checksum(), script("a\n\nb").checksum(), "a blank line counts");
        assertNotEquals(script("a\nb").checksum(), script("a\nb\n").checksum(), "a final newline counts");
    }

    private static Script script(String text) {
        return Script.parse("V1__x.sql", text).orElseThrow();
    }
}
