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
package io.vidocq.runtime.cli;

import io.vidocq.runtime.tooling.MigrationAnalyzer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vidocq/vidocq#1402: {@code vidocq migrate analyze} prints the report and exits with 0 when the analysis is done,
 * with 1 when {@code --fail-on-blockers} is given and the project has a blocker, and with 2 when the command line
 * cannot be followed (the message goes to stderr, nothing to stdout). It writes nothing.
 */
class CommandRunnerMigrateTest {

    private static final String POM_HEAD = """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <parent>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-starter-parent</artifactId>
                <version>3.4.1</version>
              </parent>
              <artifactId>demo</artifactId>
              <dependencies>
                <dependency>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter-web</artifactId>
                </dependency>
            """;
    private static final String VALIDATION = """
                <dependency>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter-validation</artifactId>
                </dependency>
            """;
    private static final String POM_TAIL = """
              </dependencies>
            </project>
            """;

    @TempDir
    Path dir;

    /** Spring Boot, a starter that has no Vidocq counterpart yet (a blocker) and one that has (a change). */
    private Path withBlocker() throws IOException {
        return project("blocked", POM_HEAD + VALIDATION + POM_TAIL);
    }

    /** Spring Boot, a change and nothing that blocks. */
    private Path withoutBlocker() throws IOException {
        return project("clear", POM_HEAD + POM_TAIL);
    }

    private Path project(String name, String pom) throws IOException {
        Path project = Files.createDirectories(dir.resolve(name));
        Files.writeString(project.resolve("pom.xml"), pom);
        Path resources = Files.createDirectories(project.resolve("src/main/resources"));
        Files.writeString(resources.resolve("application.properties"), "server.port=9090\n");
        return project;
    }

    @Test
    void itPrintsTheReportAndExitsWithZeroEvenWithABlocker() throws IOException {
        Path project = withBlocker();
        Output out = run(new Command.Migrate.Analyze(project, null, false));

        assertEquals(0, out.status, out.err);
        assertEquals(MigrationAnalyzer.analyze(project, null).toText(), out.out);
        assertTrue(out.out.contains("== Blockers: NONE_YET (1)"), out.out);
        assertEquals("", out.err);
    }

    @Test
    void failOnBlockersExitsWithOneWhenThereIsABlockerAndPrintsTheSameReport() throws IOException {
        Path project = withBlocker();
        Output out = run(new Command.Migrate.Analyze(project, null, true));

        assertEquals(1, out.status, out.out);
        assertEquals(MigrationAnalyzer.analyze(project, null).toText(), out.out);
    }

    @Test
    void failOnBlockersExitsWithZeroWithoutABlocker() throws IOException {
        Path project = withoutBlocker();
        Output out = run(new Command.Migrate.Analyze(project, null, true));

        assertEquals(0, out.status, out.out);
        assertTrue(out.out.contains("== Blockers: NONE_YET (0)"), out.out);
        assertTrue(out.out.contains("== Changes: CHANGE (2)"), out.out);
    }

    @Test
    void whatIsNotReadNeverFailsTheRun() throws IOException {
        Path project = withoutBlocker();
        Files.writeString(project.resolve("src/main/resources/application.yml"),
                "list:\n  - a: 1\n    b: 2\n");
        Output out = run(new Command.Migrate.Analyze(project, null, true));

        assertTrue(out.out.contains("== Not read (1)"), out.out);
        assertEquals(0, out.status, out.out);
    }

    @Test
    void theSourceIsFoundInTheProjectOrGiven() throws IOException {
        Path project = withoutBlocker();
        Output found = run(new Command.Migrate.Analyze(project, null, false));
        Output given = run(new Command.Migrate.Analyze(project, "spring-boot", false));

        assertTrue(found.out.startsWith("Migration analysis: spring-boot (detected)\n"), found.out);
        assertTrue(given.out.startsWith("Migration analysis: spring-boot (given)\n"), given.out);
    }

    @Test
    void aGivenSourceDecidesWhichTableIsUsed() throws IOException {
        Path project = withoutBlocker();
        Output out = run(new Command.Migrate.Analyze(project, "quarkus", false));

        assertEquals(0, out.status, out.err);
        assertEquals(MigrationAnalyzer.analyze(project, "quarkus").toText(), out.out);
        assertTrue(out.out.startsWith("Migration analysis: quarkus (given)\n"), out.out);
    }

    @Test
    void theDirectoryDefaultsToTheCurrentOne() throws IOException {
        Path project = withBlocker();
        Output out = capture(() -> CommandRunner.runMigrateAnalyze(new Command.Migrate.Analyze(null, null, false),
                project));

        assertEquals(0, out.status, out.err);
        assertEquals(MigrationAnalyzer.analyze(project, null).toText(), out.out);
    }

    @Test
    void anUnknownSourceIsAUsageErrorOnStderrAndNothingOnStdout() throws IOException {
        Output out = run(new Command.Migrate.Analyze(withBlocker(), "tomcat", true));

        assertEquals(2, out.status);
        assertEquals("", out.out);
        assertTrue(out.err.contains("unknown source 'tomcat'") && out.err.contains("spring-boot"), out.err);
    }

    @Test
    void aProjectThatCannotBeRecognisedIsAUsageError() throws IOException {
        Path empty = Files.createDirectories(dir.resolve("empty"));
        Output out = run(new Command.Migrate.Analyze(empty, null, false));

        assertEquals(2, out.status);
        assertEquals("", out.out);
        assertTrue(out.err.contains("cannot tell which runtime") && out.err.contains("wildfly"), out.err);
    }

    @Test
    void anAmbiguousProjectIsAUsageErrorAndAGivenSourceSolvesIt() throws IOException {
        Path project = project("both", POM_HEAD + """
                    <dependency>
                      <groupId>io.quarkus</groupId>
                      <artifactId>quarkus-rest</artifactId>
                    </dependency>
                """ + POM_TAIL);

        Output ambiguous = run(new Command.Migrate.Analyze(project, null, false));
        Output solved = run(new Command.Migrate.Analyze(project, "quarkus", false));

        assertEquals(2, ambiguous.status);
        assertEquals("", ambiguous.out);
        assertTrue(ambiguous.err.contains("ambiguous"), ambiguous.err);
        assertEquals(0, solved.status, solved.err);
    }

    @Test
    void aDirectoryThatDoesNotExistOrIsAFileIsAUsageError() throws IOException {
        Path file = Files.writeString(dir.resolve("file.txt"), "x");

        for (Path path : List.of(dir.resolve("missing"), file)) {
            Output out = run(new Command.Migrate.Analyze(path, "spring-boot", false));

            assertEquals(2, out.status, path.toString());
            assertEquals("", out.out);
            assertTrue(out.err.contains("not a directory"), out.err);
        }
    }

    @Test
    void itWritesNothing() throws IOException {
        Path project = withBlocker();
        List<String> before = tree(project);
        String pom = Files.readString(project.resolve("pom.xml"));

        run(new Command.Migrate.Analyze(project, null, true));

        assertEquals(before, tree(project));
        assertEquals(pom, Files.readString(project.resolve("pom.xml")));
    }

    @Test
    void aControlCharacterOfTheProjectDoesNotReachTheTerminal() throws IOException {
        Path project = withoutBlocker();
        Files.writeString(project.resolve("src/main/resources/application.properties"),
                "server.port=9090\nspring.sneaky\u001b[2J=1\n");

        Output out = run(new Command.Migrate.Analyze(project, null, false));

        assertFalse(out.out.contains("\u001b"), out.out);
        assertTrue(out.out.contains("spring.sneaky\\u001B[2J"), out.out);
        assertEquals(0, out.status, out.err);
    }

    private static List<String> tree(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.map(p -> root.relativize(p) + ":" + (Files.isRegularFile(p) ? p.toFile().length() : -1))
                    .sorted().toList();
        }
    }

    private Output run(Command.Migrate.Analyze command) {
        return capture(() -> CommandRunner.runMigrateAnalyze(command, dir));
    }

    private record Output(int status, String out, String err) {}

    private static Output capture(IntSupplier action) {
        PrintStream stdout = System.out;
        PrintStream stderr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            int status = action.getAsInt();
            return new Output(status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(stdout);
            System.setErr(stderr);
        }
    }
}
