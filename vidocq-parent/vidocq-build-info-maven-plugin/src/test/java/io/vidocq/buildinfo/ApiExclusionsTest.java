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
package io.vidocq.buildinfo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The reviewed exclusion file of a module, {@code japicmp-excludes.txt} (Vidocq/vidocq#288): one incompatible change
 * the 1.x promise lets through, per line, with the reason and the date it was agreed. A line without either is
 * refused: the file is read in review, and it must say why.
 */
class ApiExclusionsTest {

    @TempDir
    Path dir;

    @Test
    void anEntryNamesTheElementTheReasonAndTheDate() throws IOException {
        Path file = file("""
                # What the 1.x promise lets through, one line per element: element | reason | date (yyyy-MM-dd)

                io.vidocq.jakartaee.foy.spi.cdi.BeanProvider | removed: forRemoval since 1.2.0, ticket Vidocq/vidocq#1 | 2027-03-01
                io.vidocq.jakartaee.foy.spi.session.SessionStore#legacy(java.lang.String) | method went private | 2027-03-02
                """);

        List<ApiExclusions.Entry> entries = ApiExclusions.read(file);

        assertEquals(List.of(
                new ApiExclusions.Entry("io.vidocq.jakartaee.foy.spi.cdi.BeanProvider",
                        "removed: forRemoval since 1.2.0, ticket Vidocq/vidocq#1", LocalDate.of(2027, 3, 1)),
                new ApiExclusions.Entry("io.vidocq.jakartaee.foy.spi.session.SessionStore#legacy(java.lang.String)",
                        "method went private", LocalDate.of(2027, 3, 2))), entries);
    }

    @Test
    void aMissingFileExcludesNothing() throws IOException {
        assertEquals(List.of(), ApiExclusions.read(dir.resolve("japicmp-excludes.txt")));
    }

    @Test
    void anEntryWithoutAReasonIsRefusedWithItsLine() throws IOException {
        IllegalArgumentException refused = refused("# header\nio.vidocq.foy.Gone |  | 2027-03-01\n");

        assertTrue(refused.getMessage().contains("japicmp-excludes.txt:2"), refused.getMessage());
        assertTrue(refused.getMessage().contains("reason"), refused.getMessage());
    }

    @Test
    void anEntryWithoutADateOrWithABadOneIsRefused() throws IOException {
        IllegalArgumentException noDate = refused("io.vidocq.jakartaee.foy.Gone | because\n");
        IllegalArgumentException badDate = refused("io.vidocq.jakartaee.foy.Gone | because | 1 March\n");

        assertTrue(noDate.getMessage().contains("date"), noDate.getMessage());
        assertTrue(badDate.getMessage().contains("1 March"), badDate.getMessage());
    }

    @Test
    void aBlanketExclusionIsRefused() throws IOException {
        for (String element : List.of("*", "io.vidocq.*", "@java.lang.Deprecated")) {
            IllegalArgumentException refused = refused(element + " | because | 2027-03-01\n");
            assertTrue(refused.getMessage().contains(element), refused.getMessage());
        }
    }

    @Test
    void aPackageOrAClassOrAMemberIsAnElement() throws IOException {
        Path file = file("""
                io.vidocq.jakartaee.foy.spi.cdi.* | the package went | 2027-03-01
                io.vidocq.jakartaee.foy.spi.cdi.BeanProvider$Nested | nested type | 2027-03-01
                io.vidocq.jakartaee.foy.spi.cdi.BeanProvider#FIELD | field | 2027-03-01
                """);

        assertEquals(3, ApiExclusions.read(file).size());
    }

    /** Writes the file and returns what reading it refuses with. */
    private IllegalArgumentException refused(String content) throws IOException {
        Path file = file(content);
        return assertThrows(IllegalArgumentException.class, () -> ApiExclusions.read(file), content);
    }

    private Path file(String content) throws IOException {
        return Files.writeString(dir.resolve("japicmp-excludes.txt"), content);
    }
}
