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
 * An application written for 0.5 that declares an artifact the 1.0.0 line no longer publishes. Its dependencies do
 * not resolve, so the Extensions check can only say that Maven failed: {@code vidocq doctor} names the artifact and
 * what replaces it. The H2 jar only changed its coordinates (Vidocq/vidocq#764), which {@code --fix} moves
 * (BUG-20270101-10). The Flyway and Liquibase extensions are removed: {@code --fix} leaves them, and the
 * migrations, to the developer (BUG-20270101-10), but takes away a {@code requires} of their Java module, which
 * javac cannot find (BUG-20270101-12).
 */
class RemovedArtifactsDoctorTest {

    private static final String REMOVED_CHECK = "Removed extensions";
    private static final String MODULE_CHECK = "Module directives";
    private static final String ESSENTIALS = "io.vidocq.runtime.extensions.essentials";
    private static final ExtensionCoordinate FLYWAY =
            new ExtensionCoordinate(ESSENTIALS, "vidocq-runtime-flyway-migration-extension");
    private static final ExtensionCoordinate LIQUIBASE =
            new ExtensionCoordinate(ESSENTIALS, "vidocq-runtime-liquibase-migration-extension");
    private static final String FLYWAY_MODULE = ESSENTIALS + ".migration.flyway";
    private static final ExtensionCoordinate OLD_H2 = new ExtensionCoordinate(
            "io.vidocq.runtime.extensions.module.repackaged", "vidocq-runtime-h2-module-repackaged");
    private static final String SCRIPT = "src/main/resources/db/migration/V1__init.sql";

    private static Path create(Path dir) throws IOException {
        ProjectScaffolder.scaffold(new ProjectSpec("demo", "com.acme", "com.acme.demo", Set.of("pool-mansart"), null,
                false), dir, "1.0.0", new RecordingReporter());
        return dir.resolve("demo");
    }

    private static void declare(Path project, ExtensionCoordinate coordinate) throws IOException {
        Path pom = project.resolve("pom.xml");
        Files.writeString(pom, PomEditor.add(Files.readString(pom), coordinate, null).pom());
    }

    /** The lines the 0.5 CLI wrote for {@code migration-flyway}, and a script of the application. */
    private static Path withFlyway(Path dir) throws IOException {
        Path project = create(dir);
        declare(project, FLYWAY);
        writeFlywayDirectives(project);
        Files.createDirectories(project.resolve(SCRIPT).getParent());
        Files.writeString(project.resolve(SCRIPT), "create table book (id bigint primary key);\n");
        return project;
    }

    private static void writeFlywayDirectives(Path project) throws IOException {
        Path moduleInfo = project.resolve(ApplicationDoctor.MODULE_INFO);
        Files.writeString(moduleInfo, ModuleInfoEditor.add(Files.readString(moduleInfo), "migration-flyway",
                List.of("requires " + FLYWAY_MODULE, "opens db.migration")).source());
    }

    private static Map<String, Diagnostic> check(Path project) {
        return ProjectDoctor.check(ProjectDoctor.read(project, port -> true)).stream()
                .collect(Collectors.toMap(Diagnostic::name, Function.identity()));
    }

    // -------------------------------------------------------------------------
    // The repackaged H2 jar: renamed, moved by --fix
    // -------------------------------------------------------------------------

    @Test
    void theH2ArtifactOfZeroFiveFailsTheDoctorWithItsNewName(@TempDir Path dir) throws IOException {
        Path project = create(dir);
        declare(project, OLD_H2);

        Diagnostic coordinates = check(project).get(ProjectDoctor.COORDINATES_CHECK);

        assertEquals(Diagnostic.Status.FAIL, coordinates.status(), String.valueOf(coordinates));
        assertTrue(coordinates.fixable());
        assertTrue(coordinates.detail()
                        .contains("vidocq-runtime-h2-module-repackaged → vidocq-runtime-h2-repackaged"),
                coordinates.detail());
        assertTrue(coordinates.detail().contains(
                "io.vidocq.runtime.extensions.module.repackaged → io.vidocq.runtime.extensions.repackaged"),
                coordinates.detail());
    }

    @Test
    void theFixMovesTheH2Artifact(@TempDir Path dir) throws IOException {
        Path project = create(dir);
        declare(project, OLD_H2);

        assertTrue(ProjectDoctor.fix(project, "1.0.0", new RecordingReporter()));

        String pom = Files.readString(project.resolve("pom.xml"));
        assertTrue(PomDependencies.contains(pom, new ExtensionCoordinate("io.vidocq.runtime.extensions.repackaged",
                "vidocq-runtime-h2-repackaged")), pom);
        assertFalse(pom.contains("module.repackaged") || pom.contains("h2-module"), pom);
        assertFalse(check(project).containsKey(ProjectDoctor.COORDINATES_CHECK));
    }

    // -------------------------------------------------------------------------
    // Flyway and Liquibase: removed, reported, left to the developer
    // -------------------------------------------------------------------------

    @Test
    void theFlywayExtensionFailsTheDoctorWithItsReplacement(@TempDir Path dir) throws IOException {
        Diagnostic removed = check(withFlyway(dir)).get(REMOVED_CHECK);

        assertEquals(Diagnostic.Status.FAIL, removed.status(), String.valueOf(removed));
        assertTrue(removed.detail().contains(FLYWAY + " (migration-flyway) → migration-vdsmlt"), removed.detail());
        assertFalse(removed.fixable(), "replacing it is the developer's call: the history of the database moves first");
        assertTrue(removed.hint().contains("vdsmlt_schema_history") && removed.hint().contains("#vdsmlt-from-flyway")
                && removed.hint().contains("vidocq extension remove migration-flyway"), removed.hint());
    }

    @Test
    void theLiquibaseExtensionFailsTheDoctorWithItsReplacement(@TempDir Path dir) throws IOException {
        Path project = create(dir);
        declare(project, LIQUIBASE);

        Diagnostic removed = check(project).get(REMOVED_CHECK);

        assertEquals(Diagnostic.Status.FAIL, removed.status(), String.valueOf(removed));
        assertTrue(removed.detail().contains(LIQUIBASE + " (migration-liquibase) → migration-vdsmlt"),
                removed.detail());
        assertTrue(removed.hint().contains("#liquibase-removed"), removed.hint());
    }

    @Test
    void theFixLeavesTheFlywayExtensionAndTheMigrations(@TempDir Path dir) throws IOException {
        Path project = withFlyway(dir);

        ProjectDoctor.fix(project, "1.0.0", new RecordingReporter());

        assertTrue(PomDependencies.contains(Files.readString(project.resolve("pom.xml")), FLYWAY));
        assertEquals("create table book (id bigint primary key);\n", Files.readString(project.resolve(SCRIPT)));
        assertTrue(Files.readString(project.resolve(ApplicationDoctor.MODULE_INFO)).contains("opens db.migration;"),
                "an extension of the application's own may still run Flyway on those scripts");
        assertEquals(Diagnostic.Status.FAIL, check(project).get(REMOVED_CHECK).status());
    }

    @Test
    void aProjectWithoutARemovedArtifactHasNoSuchCheck(@TempDir Path dir) throws IOException {
        assertFalse(check(create(dir)).containsKey(REMOVED_CHECK));
    }

    // -------------------------------------------------------------------------
    // A requires of a Java module no Vidocq artifact provides any more
    // -------------------------------------------------------------------------

    /** The dependency was removed by hand, or by its coordinate, and its directives stayed. */
    @Test
    void aRequiresOfARemovedVidocqModuleFailsTheModuleDirectives(@TempDir Path dir) throws IOException {
        Path project = create(dir);
        writeFlywayDirectives(project);

        Diagnostic directives = check(project).get(MODULE_CHECK);

        assertEquals(Diagnostic.Status.FAIL, directives.status(), String.valueOf(directives));
        assertTrue(directives.detail().contains("requires " + FLYWAY_MODULE) && directives.detail()
                .contains("migration-flyway"), directives.detail());
        assertTrue(directives.fixable());
    }

    @Test
    void theFixTakesAwayTheRequiresOfARemovedVidocqModule(@TempDir Path dir) throws IOException {
        Path project = create(dir);
        writeFlywayDirectives(project);
        RecordingReporter reporter = new RecordingReporter();

        assertTrue(ProjectDoctor.fix(project, "1.0.0", reporter));

        String moduleInfo = Files.readString(project.resolve(ApplicationDoctor.MODULE_INFO));
        assertFalse(moduleInfo.contains(FLYWAY_MODULE), moduleInfo);
        assertEquals(Diagnostic.Status.OK, check(project).get(MODULE_CHECK).status(),
                String.valueOf(check(project).get(MODULE_CHECK)));
        assertTrue(reporter.lines.stream().anyMatch(l -> l.startsWith("success: module-info.java: removed requires "
                + FLYWAY_MODULE)), reporter.lines.toString());
    }

    /** A {@code requires static} or {@code requires transitive} stops javac as well, and goes the same way. */
    @Test
    void theFixTakesAwayARequiresWithAModifier(@TempDir Path dir) throws IOException {
        Path project = create(dir);
        Path moduleInfo = project.resolve(ApplicationDoctor.MODULE_INFO);
        String created = Files.readString(moduleInfo);
        int close = created.lastIndexOf('}');
        Files.writeString(moduleInfo, created.substring(0, close) + "    requires static " + FLYWAY_MODULE + ";\n"
                + "    requires  transitive " + ESSENTIALS + ".migration.liquibase ; // by hand\n"
                + created.substring(close));
        assertEquals(Diagnostic.Status.FAIL, check(project).get(MODULE_CHECK).status());

        ProjectDoctor.fix(project, "1.0.0", new RecordingReporter());

        String fixed = Files.readString(moduleInfo);
        assertFalse(fixed.contains(".migration."), fixed);
        String body = created.substring(created.indexOf('{') + 1, created.lastIndexOf('}')).strip();
        assertTrue(fixed.contains(body), fixed);
        assertEquals(Diagnostic.Status.OK, check(project).get(MODULE_CHECK).status());
    }
}
