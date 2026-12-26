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

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The shape of a migration report and of its text (Vidocq/vidocq#1402). */
class MigrationReportTest {

    private static MigrationFinding finding(String file, int line, MigrationStatus status, String what) {
        return new MigrationFinding(file, line, MigrationKind.CONFIG, status, what, "the counterpart of " + what,
                "x.adoc#a");
    }

    private static MigrationReport report(List<MigrationFinding> findings) {
        return new MigrationReport("spring-boot", true, findings,
                List.of(new MigrationReport.Note("src/main/resources/application.yml", 12,
                        "not read: list of mappings")),
                List.of("com.acme:acme-lib"), List.of("my.key"), 5, 0);
    }

    @Test
    void findingsAreSortedByFileThenLineWhateverTheOrderGiven() {
        MigrationReport report = report(List.of(
                finding("b.properties", 1, MigrationStatus.SAME, "key a"),
                finding("a.properties", 9, MigrationStatus.SAME, "key b"),
                finding("a.properties", 2, MigrationStatus.CHANGE, "key c")));
        assertEquals(List.of("a.properties:2", "a.properties:9", "b.properties:1"),
                report.findings().stream().map(f -> f.file() + ":" + f.line()).toList());
    }

    @Test
    void theSummaryCountsPerStatus() {
        MigrationReport report = report(List.of(
                finding("a", 1, MigrationStatus.SAME, "x"), finding("a", 2, MigrationStatus.SAME, "y"),
                finding("a", 3, MigrationStatus.CHANGE, "z"), finding("a", 4, MigrationStatus.NONE_YET, "w")));
        assertEquals(new MigrationReport.Summary(2, 1, 1, 1, 5, 0, 2), report.summary());
    }

    @Test
    void theTextHasBlockersFirstThenChangesThenSameThenTheSummary() {
        MigrationReport report = report(List.of(
                finding("a.properties", 1, MigrationStatus.SAME, "key same"),
                finding("a.properties", 2, MigrationStatus.CHANGE, "key change"),
                finding("a.properties", 3, MigrationStatus.NONE_YET, "key blocker"),
                finding("0.properties", 7, MigrationStatus.NONE_YET, "key early blocker")));
        assertEquals("""
                Migration analysis: spring-boot (detected)

                == Blockers: NONE_YET (2)
                0.properties:7  NONE_YET  key early blocker -> the counterpart of key early blocker  (x.adoc#a)
                a.properties:3  NONE_YET  key blocker -> the counterpart of key blocker  (x.adoc#a)

                == Changes: CHANGE (1)
                a.properties:2  CHANGE  key change -> the counterpart of key change  (x.adoc#a)

                == Same: SAME (1)
                a.properties:1  SAME  key same -> the counterpart of key same  (x.adoc#a)

                == Not read (1)
                src/main/resources/application.yml:12  not read: list of mappings

                == Not in the table: dependencies (1)
                com.acme:acme-lib

                == Not in the table: configuration keys (1)
                my.key

                Summary: 2 blockers, 1 changes, 1 same, 1 not read, 2 not in the table; 5 files read, 0 skipped
                """, report.toText());
    }

    @Test
    void anEmptyReportKeepsEverySection() {
        MigrationReport report = new MigrationReport("quarkus", false, List.of(), List.of(), List.of(), List.of(), 0, 0);
        assertEquals("""
                Migration analysis: quarkus (given)

                == Blockers: NONE_YET (0)

                == Changes: CHANGE (0)

                == Same: SAME (0)

                == Not read (0)

                == Not in the table: dependencies (0)

                == Not in the table: configuration keys (0)

                Summary: 0 blockers, 0 changes, 0 same, 0 not read, 0 not in the table; 0 files read, 0 skipped
                """, report.toText());
    }

    @Test
    void theListsOfWhatIsNotInTheTableAreCapped() {
        List<String> keys = IntStream.range(0, 25).mapToObj(i -> String.format("key.%02d", i)).toList();
        MigrationReport report = new MigrationReport("quarkus", true, List.of(), List.of(), List.of(), keys, 1, 0);
        String text = report.toText();
        assertTrue(text.contains("key.19\n... and 5 more\n"), text);
        assertTrue(!text.contains("key.20"), text);
        assertEquals(25, report.unknownKeys().size());
        assertTrue(text.contains("25 not in the table"), text);
    }

    @Test
    void theListsOfTheReportCannotBeChanged() {
        MigrationReport report = report(new ArrayList<>(List.of(finding("a", 1, MigrationStatus.SAME, "x"))));
        List<MigrationFinding> findings = report.findings();
        List<MigrationReport.Note> notes = report.notes();
        List<String> keys = report.unknownKeys();
        List<String> dependencies = report.unknownDependencies();
        assertThrows(UnsupportedOperationException.class, findings::clear);
        assertThrows(UnsupportedOperationException.class, notes::clear);
        assertThrows(UnsupportedOperationException.class, keys::clear);
        assertThrows(UnsupportedOperationException.class, dependencies::clear);
    }

    @Test
    void aFindingWithoutALineSaysSoWithZero() {
        MigrationReport report = report(List.of(finding("server.xml", 0, MigrationStatus.CHANGE, "file server.xml")));
        assertTrue(report.toText().contains("server.xml:0  CHANGE  file server.xml -> "), report.toText());
    }
}
