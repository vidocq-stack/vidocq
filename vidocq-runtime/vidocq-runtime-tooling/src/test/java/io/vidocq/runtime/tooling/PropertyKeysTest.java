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
package io.vidocq.runtime.tooling;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The keys of a {@code .properties} file, with their lines, for the migration analysis (Vidocq/vidocq#1402). */
class PropertyKeysTest {

    private static List<String> keys(String text) {
        return PropertyKeys.read(text).stream().map(k -> k.line() + " " + k.key()).toList();
    }

    @Test
    void aKeyEndsAtTheFirstEqualsColonOrBlank() {
        assertEquals(List.of("1 a.b", "2 c.d", "3 e.f", "4 g"), keys("a.b=1\nc.d: 2\ne.f 3\ng\n"));
    }

    @Test
    void commentsAndBlankLinesAreSkipped() {
        assertEquals(List.of("4 a", "5 b"), keys("# c\n! d\n\n  a = 1\n\tb=2\n"));
    }

    @Test
    void aContinuedLineIsOneEntryAtTheLineItStarts() {
        assertEquals(List.of("1 a", "4 b"), keys("a=one \\\n   two \\\n   three\nb=4\n"));
    }

    @Test
    void anEscapedSeparatorStaysInTheKey() {
        assertEquals(List.of("1 a:b", "2 c d", "3 e=f"), keys("a\\:b=1\nc\\ d=2\ne\\=f=3\n"));
    }

    @Test
    void windowsLineEndsAndAByteOrderMarkChangeNothing() {
        assertEquals(List.of("1 a", "2 b"), keys("﻿a=1\r\nb=2\r\n"));
    }

    @Test
    void aQuotedNameKeepsItsQuotes() {
        assertEquals(List.of("1 quarkus.datasource.\"my-ds\".jdbc.url"),
                keys("quarkus.datasource.\"my-ds\".jdbc.url=jdbc:h2:mem:x\n"));
    }

    @Test
    void aProfilePrefixStaysInTheKey() {
        assertEquals(List.of("1 %dev.quarkus.http.port"), keys("%dev.quarkus.http.port=1\n"));
    }

    @Test
    void anEmptyFileHasNoKey() {
        assertEquals(List.of(), keys(""));
    }
}
