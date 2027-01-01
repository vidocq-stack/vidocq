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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vidocq/vidocq#1477: an application written for 0.5 names bricks and extensions that moved in 0.6.0. Its build
 * stops on "version is missing", as the BOM manages only the new coordinates: {@code vidocq doctor} says why and
 * names the new ones, the other checks read the project as the fix leaves it, and {@code --fix} moves the pom,
 * {@code module-info.java}, the sources and the service files.
 */
class LegacyCoordinatesDoctorTest {

    private static final String EXTENSIONS = "io.vidocq.runtime.extensions.jakartaee";
    private static final String SOURCE = "src/main/java/com/acme/demo/Hello.java";
    private static final String SERVICE = "src/main/resources/META-INF/services/io.vidocq.vauban.spi.Plugin";

    /** A project {@code vidocq create} writes, then put back on the names of 0.5. */
    private static Path zeroFiveProject(Path dir) throws IOException {
        ProjectScaffolder.scaffold(new ProjectSpec("demo", "com.acme", "com.acme.demo",
                Set.of("rest-cassini", "jwt-cervantes"), null, false), dir, "0.6.0", new RecordingReporter());
        Path project = dir.resolve("demo");
        replace(project.resolve("pom.xml"), "<groupId>" + EXTENSIONS + "</groupId>",
                "<groupId>" + EXTENSIONS + ".core</groupId>");
        replace(project.resolve(ApplicationDoctor.MODULE_INFO), EXTENSIONS + ".cassini", EXTENSIONS + ".core.cassini");
        Files.createDirectories(project.resolve(SOURCE).getParent());
        Files.writeString(project.resolve(SOURCE), """
                package com.acme.demo;

                import io.vidocq.cassini.api.Rest;

                public class Hello {}
                """);
        Files.createDirectories(project.resolve(SERVICE).getParent());
        Files.writeString(project.resolve(SERVICE), "com.acme.demo.Hello\n");
        return project;
    }

    private static void replace(Path file, String from, String to) throws IOException {
        String text = Files.readString(file);
        assertTrue(text.contains(from), from + " not in:\n" + text);
        Files.writeString(file, text.replace(from, to));
    }

    private static Map<String, Diagnostic> check(Path project) {
        return ProjectDoctor.check(ProjectDoctor.read(project, port -> true)).stream()
                .collect(Collectors.toMap(Diagnostic::name, Function.identity()));
    }

    @Test
    void theNamesOfZeroFiveFailTheDoctorWithTheirNewNames(@TempDir Path dir) throws IOException {
        Diagnostic coordinates = check(zeroFiveProject(dir)).get(ProjectDoctor.COORDINATES_CHECK);

        assertEquals(Diagnostic.Status.FAIL, coordinates.status());
        assertTrue(coordinates.fixable());
        assertTrue(coordinates.detail().contains(EXTENSIONS + ".core → " + EXTENSIONS), coordinates.detail());
        assertTrue(coordinates.detail().contains("io.vidocq.cassini → io.vidocq.jakartaee.cassini"),
                coordinates.detail());
        assertTrue(coordinates.hint().contains("vidocq doctor --fix"), coordinates.hint());
    }

    /** Cassini is declared, under its old groupId: no check says that JWT lacks it. */
    @Test
    void theOtherChecksSeeTheExtensionsUnderTheirOldNames(@TempDir Path dir) throws IOException {
        Map<String, Diagnostic> checks = check(zeroFiveProject(dir));

        Diagnostic required = checks.get("Required extensions");
        assertTrue(required == null || !required.detail().contains("rest-cassini"), String.valueOf(required));
        assertEquals(Diagnostic.Status.OK, checks.get("Module directives").status(),
                String.valueOf(checks.get("Module directives")));
    }

    @Test
    void theFixMovesThePomTheModuleTheSourcesAndTheServiceFiles(@TempDir Path dir) throws IOException {
        Path project = zeroFiveProject(dir);

        assertTrue(ProjectDoctor.fix(project, "0.6.0", new RecordingReporter()));

        assertFalse(Files.readString(project.resolve("pom.xml")).contains(EXTENSIONS + ".core"));
        assertTrue(Files.readString(project.resolve(ApplicationDoctor.MODULE_INFO))
                .contains("requires " + EXTENSIONS + ".cassini;"));
        assertTrue(Files.readString(project.resolve(SOURCE)).contains("import io.vidocq.jakartaee.cassini.api.Rest;"));
        assertFalse(Files.exists(project.resolve(SERVICE)));
        assertEquals("com.acme.demo.Hello\n", Files.readString(project.resolve(
                "src/main/resources/META-INF/services/io.vidocq.jakartaee.vauban.spi.Plugin")));
        assertFalse(check(project).containsKey(ProjectDoctor.COORDINATES_CHECK));
    }

    /** BUG-20270101-14: the fix said "2 change(s)" for 11 lines in 2 files; it says what it counts. */
    @Test
    void theFixCountsTheLinesAndTheFilesItChanged(@TempDir Path dir) throws IOException {
        Path project = zeroFiveProject(dir);
        long lines = 0;
        for (Path file : List.of(project.resolve("pom.xml"), project.resolve(ApplicationDoctor.MODULE_INFO),
                project.resolve(SOURCE), project.resolve(SERVICE))) {
            lines += Files.readString(file).lines()
                    .filter(l -> l.contains(EXTENSIONS + ".core") || l.contains("io.vidocq.cassini")).count();
        }
        RecordingReporter reporter = new RecordingReporter();

        ProjectDoctor.fix(project, "0.6.0", reporter);

        String expected = "success: Moved the names of Vidocq 0.5 (" + lines + " line(s) in 3 file(s): pom.xml,"
                + " src/main/java/com/acme/demo/Hello.java, src/main/java/module-info.java; 1 file(s) renamed:"
                + " " + SERVICE + " (Vidocq/vidocq#1477))";
        assertTrue(reporter.lines.contains(expected), expected + "\nin\n" + reporter.lines);
    }

    @Test
    void aProjectOnTheNewNamesHasNoCoordinatesCheck(@TempDir Path dir) throws IOException {
        ProjectScaffolder.scaffold(new ProjectSpec("demo", "com.acme", "com.acme.demo", Set.of("rest-cassini"), null,
                false), dir, "0.6.0", new RecordingReporter());

        assertEquals(List.of(), ProjectDoctor.check(ProjectDoctor.read(dir.resolve("demo"), port -> true)).stream()
                .filter(d -> d.name().equals(ProjectDoctor.COORDINATES_CHECK)).toList());
    }
}
