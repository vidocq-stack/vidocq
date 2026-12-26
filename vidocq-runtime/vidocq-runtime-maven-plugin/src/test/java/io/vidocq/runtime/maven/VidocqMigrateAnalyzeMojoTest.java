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

import io.vidocq.runtime.tooling.MigrationAnalyzer;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code vidocq:migrate-analyze}, the report of {@code vidocq migrate analyze} (Vidocq/vidocq#1402): the same text,
 * through the build log; a build that fails only for {@code -Dvidocq.migrate.failOnBlockers}, or for a command line it
 * cannot follow.
 */
class VidocqMigrateAnalyzeMojoTest {

    private static final String WEB = "spring-boot-starter-web";
    private static final String VALIDATION = "spring-boot-starter-validation";

    @TempDir
    Path dir;

    private final List<String> infos = new ArrayList<>();
    private final List<String> others = new ArrayList<>();

    /** A Spring Boot project of one module that depends on the given starters, and sets a port. */
    private Path project(String... starters) throws IOException {
        StringBuilder pom = new StringBuilder("<project xmlns=\"http://maven.apache.org/POM/4.0.0\">")
                .append("<modelVersion>4.0.0</modelVersion><artifactId>demo</artifactId>")
                .append("<parent><groupId>org.springframework.boot</groupId>")
                .append("<artifactId>spring-boot-starter-parent</artifactId><version>3.4.1</version></parent>")
                .append("<dependencies>");
        for (String starter : starters) {
            pom.append("<dependency><groupId>org.springframework.boot</groupId><artifactId>").append(starter)
                    .append("</artifactId></dependency>");
        }
        Files.writeString(dir.resolve("pom.xml"), pom.append("</dependencies></project>"));
        Path resources = Files.createDirectories(dir.resolve("src/main/resources"));
        Files.writeString(resources.resolve("application.properties"), "server.port=9090\n");
        return dir;
    }

    @Test
    void theReportIsTheOneOfTheCommandLogged() throws Exception {
        Path project = project(WEB, VALIDATION);

        mojo(project, null, false).execute();

        assertEquals(MigrationAnalyzer.analyze(project, null).toText(), String.join("\n", infos) + "\n");
        assertTrue(infos.contains("== Blockers: NONE_YET (1)"), infos.toString());
        assertEquals(List.of(), others);
    }

    @Test
    void aBlockerDoesNotFailTheBuildUnlessAskedTo() throws Exception {
        VidocqMigrateAnalyzeMojo mojo = mojo(project(WEB, VALIDATION), null, false);

        assertDoesNotThrow(mojo::execute);

        assertTrue(infos.contains("== Blockers: NONE_YET (1)"), infos.toString());
    }

    @Test
    void failOnBlockersFailsTheBuildAfterTheReportWithTheCount() throws Exception {
        Path project = project(WEB, VALIDATION);

        MojoFailureException e = assertThrows(MojoFailureException.class,
                () -> mojo(project, null, true).execute());

        assertTrue(e.getMessage().contains("1 blocker"), e.getMessage());
        assertEquals(MigrationAnalyzer.analyze(project, null).toText(), String.join("\n", infos) + "\n");
    }

    @Test
    void failOnBlockersPassesWithoutABlocker() throws Exception {
        mojo(project(WEB), null, true).execute();

        assertTrue(infos.contains("== Blockers: NONE_YET (0)"), infos.toString());
    }

    @Test
    void whatIsNotReadNeverFailsTheBuild() throws Exception {
        Path project = project(WEB);
        Files.writeString(project.resolve("src/main/resources/application.yml"), "list:\n  - a: 1\n    b: 2\n");

        mojo(project, null, true).execute();

        assertTrue(infos.contains("== Not read (1)"), infos.toString());
    }

    @Test
    void aGivenSourceIsUsed() throws Exception {
        Path project = project(WEB);

        mojo(project, "quarkus", false).execute();

        assertEquals("Migration analysis: quarkus (given)", infos.getFirst());
        assertEquals(MigrationAnalyzer.analyze(project, "quarkus").toText(), String.join("\n", infos) + "\n");
    }

    @Test
    void anUnknownSourceFailsTheBuildWithTheReasonAndLogsNoReport() throws Exception {
        Path project = project(WEB);

        MojoFailureException e = assertThrows(MojoFailureException.class,
                () -> mojo(project, "tomcat", true).execute());

        assertTrue(e.getMessage().contains("unknown source 'tomcat'") && e.getMessage().contains("spring-boot"),
                e.getMessage());
        assertEquals(List.of(), infos);
    }

    @Test
    void aProjectThatCannotBeRecognisedFailsTheBuildWithTheSourcesToPass() {
        MojoFailureException e = assertThrows(MojoFailureException.class,
                () -> mojo(dir, null, false).execute());

        assertTrue(e.getMessage().contains("cannot tell which runtime") && e.getMessage().contains("wildfly"),
                e.getMessage());
        assertEquals(List.of(), infos);
    }

    @Test
    void aDirectoryThatIsNoDirectoryFailsTheBuild() {
        MojoFailureException e = assertThrows(MojoFailureException.class,
                () -> mojo(dir.resolve("missing"), "spring-boot", false).execute());

        assertTrue(e.getMessage().contains("not a directory"), e.getMessage());
    }

    @Test
    void itWritesNothing() throws Exception {
        Path project = project(WEB, VALIDATION);
        List<String> before = tree(project);

        assertThrows(MojoFailureException.class, () -> mojo(project, null, true).execute());

        assertEquals(before, tree(project));
    }

    private static List<String> tree(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.map(p -> root.relativize(p) + ":" + (Files.isRegularFile(p) ? p.toFile().length() : -1))
                    .sorted().toList();
        }
    }

    private VidocqMigrateAnalyzeMojo mojo(Path directory, String from, boolean failOnBlockers) throws Exception {
        VidocqMigrateAnalyzeMojo mojo = new VidocqMigrateAnalyzeMojo();
        set(mojo, "directory", directory.toFile());
        set(mojo, "from", from);
        set(mojo, "failOnBlockers", failOnBlockers);
        mojo.setLog(new SystemStreamLog() {
            @Override
            public void info(CharSequence content) {
                infos.add(content.toString());
            }

            @Override
            public void warn(CharSequence content) {
                others.add("warn: " + content);
            }

            @Override
            public void error(CharSequence content) {
                others.add("error: " + content);
            }
        });
        return mojo;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = VidocqMigrateAnalyzeMojo.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
