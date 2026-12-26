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
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One fixture project per source family, analysed and compared with the report the maintainers reviewed
 * (Vidocq/vidocq#1402). A fixture is a folder of {@code src/test/resources/migration-fixtures}, named after the
 * source the analysis must detect, with its expected report in {@code expected-report.txt}.
 *
 * <p>A fixture is a real project of its family, but it is never a module of this reactor and no tool must take it
 * for one: its {@code pom.xml} and its {@code .java} files carry the suffix {@code .fixture}
 * ({@code pom.xml.fixture}), which the test removes when it copies the fixture to a temporary folder. The analysis
 * then reads the project with its real names, so no code of the analysis knows about fixtures.</p>
 *
 * <p>To regenerate the expected reports after a change of the analysis or of the mapping table, run the test with
 * {@code -Dmigration.fixtures.update=true}, read the difference, and commit it.</p>
 */
class MigrationFixturesTest {

    private static final Path FIXTURES = Path.of("src", "test", "resources", "migration-fixtures");
    private static final String SUFFIX = ".fixture";
    private static final String EXPECTED = "expected-report.txt";
    private static final List<String> FAMILIES = List.of("glassfish", "open-liberty", "quarkus", "spring-boot",
            "wildfly");

    @TempDir
    Path copy;

    @Test
    void thereIsAFixtureForEachFamily() throws IOException {
        try (Stream<Path> folders = Files.list(FIXTURES)) {
            assertEquals(FAMILIES, folders.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void noFixtureHoldsAFileAToolWouldTakeForARealPomOrSource() throws IOException {
        try (Stream<Path> walk = Files.walk(FIXTURES)) {
            List<String> real = walk.filter(Files::isRegularFile).map(p -> p.getFileName().toString())
                    .filter(n -> n.equals("pom.xml") || n.endsWith(".java")).toList();
            assertEquals(List.of(), real);
        }
    }

    @Test
    void everyFixtureGivesItsExpectedReport() throws IOException {
        boolean update = Boolean.getBoolean("migration.fixtures.update");
        for (String family : FAMILIES) {
            Path directory = Files.createDirectory(copy.resolve(family));
            copyFixtureTo(family, directory);
            MigrationReport report = MigrationAnalyzer.analyze(directory, null);
            assertEquals(family, report.source(), family + ": the detected source");
            assertTrue(report.detected(), family);
            Path expected = FIXTURES.resolve(family).resolve(EXPECTED);
            if (update) {
                Files.writeString(expected, report.toText(), StandardCharsets.UTF_8);
            }
            assertEquals(Files.readString(expected, StandardCharsets.UTF_8), report.toText(), family);
        }
    }

    @Test
    void theSpringBootFixtureHasABlockerAChangeAndASameAndNothingUnreadable() throws IOException {
        Path directory = Files.createDirectory(copy.resolve("spring"));
        copyFixtureTo("spring-boot", directory);
        MigrationReport report = MigrationAnalyzer.analyze(directory, "spring-boot");
        MigrationReport.Summary summary = report.summary();
        assertTrue(summary.noneYet() > 0 && summary.change() > 0 && summary.same() > 0, summary.toString());
        assertEquals(List.of("application.yml: not read: list of mappings"), report.notes().stream()
                .map(n -> Path.of(n.file()).getFileName() + ": " + n.message()).toList());
    }

    /** Copies a fixture, giving its files their real names; the expected report is not part of the project. */
    private void copyFixtureTo(String name, Path directory) throws IOException {
        Path from = FIXTURES.resolve(name);
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path path : walk.toList()) {
                String relative = from.relativize(path).toString();
                if (relative.equals(EXPECTED) || relative.isEmpty()) {
                    continue;
                }
                Path target = directory.resolve(relative.endsWith(SUFFIX)
                        ? relative.substring(0, relative.length() - SUFFIX.length()) : relative);
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(path, target);
                }
            }
        }
    }
}
