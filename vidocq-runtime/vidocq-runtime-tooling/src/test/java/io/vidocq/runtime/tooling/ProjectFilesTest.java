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
 */
package io.vidocq.runtime.tooling;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The files a command edits stay in the project: a link to a file elsewhere is refused, never followed. */
class ProjectFilesTest {

    private static final String POM = "<project><modelVersion>4.0.0</modelVersion><artifactId>demo</artifactId>"
            + "</project>";

    @Test
    void aFileOfTheProjectIsWritten(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("src/main/resources/vidocq.properties");
        ProjectFiles.write(dir, file, "a=b\n");
        assertEquals("a=b\n", Files.readString(file));
    }

    @Test
    void aLinkToAFileOutsideTheProjectIsRefused(@TempDir Path dir) throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        Path outside = Files.writeString(dir.resolve("outside.txt"), "keep");
        Path link = Files.createSymbolicLink(project.resolve("pom.xml"), outside);
        assertThrows(IOException.class, () -> ProjectFiles.write(project, link, "x"));
        assertEquals("keep", Files.readString(outside));
    }

    @Test
    void aDanglingLinkIsNotCreatedThrough(@TempDir Path dir) throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        Path outside = dir.resolve("created.txt");
        Path link = Files.createSymbolicLink(project.resolve("vidocq.properties"), outside);
        assertThrows(IOException.class, () -> ProjectFiles.write(project, link, "x"));
        assertFalse(Files.exists(outside));
    }

    @Test
    void aFolderLinkedOutsideTheProjectIsRefused(@TempDir Path dir) throws IOException {
        Path project = Files.createDirectories(dir.resolve("project/src/main"));
        Path elsewhere = Files.createDirectories(dir.resolve("elsewhere"));
        Files.createSymbolicLink(project.resolve("resources"), elsewhere);
        assertThrows(IOException.class,
                () -> ProjectFiles.write(dir.resolve("project"), project.resolve("resources/vidocq.properties"), "x"));
        assertFalse(Files.exists(elsewhere.resolve("vidocq.properties")));
    }

    @Test
    void aProjectReachedThroughALinkIsStillEditable(@TempDir Path dir) throws IOException {
        Path real = Files.createDirectories(dir.resolve("real"));
        Path linked = Files.createSymbolicLink(dir.resolve("linked"), real);
        ProjectFiles.write(linked, linked.resolve("pom.xml"), POM);
        assertEquals(POM, Files.readString(real.resolve("pom.xml")));
    }

    @Test
    void theEditsRefuseALinkedPom(@TempDir Path dir) throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        Path other = Files.writeString(dir.resolve("other-pom.xml"), POM);
        Files.createSymbolicLink(project.resolve("pom.xml"), other);
        RecordingReporter reporter = new RecordingReporter();

        ExtensionEditor.Outcome outcome = ExtensionEditor.edit(project, List.of("rest-cassini"), true, "1.2.3", reporter);

        assertFalse(outcome.succeeded(), reporter.lines.toString());
        assertEquals(POM, Files.readString(other));
    }

    @Test
    void theEditsLeaveALinkedModuleInfoAndPropertiesAlone(@TempDir Path dir) throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve("pom.xml"), POM);
        String module = "module a.b {\n}\n";
        Path outsideModule = Files.writeString(dir.resolve("outside-module.java"), module);
        Path outsideProps = dir.resolve("outside.properties");
        Files.createDirectories(project.resolve("src/main/java"));
        Files.createDirectories(project.resolve("src/main/resources"));
        Files.createSymbolicLink(project.resolve("src/main/java/module-info.java"), outsideModule);
        Files.createSymbolicLink(project.resolve("src/main/resources/vidocq.properties"), outsideProps);

        ExtensionEditor.edit(project, List.of("pool-mansart"), true, "1.2.3", new RecordingReporter());

        assertEquals(module, Files.readString(outsideModule));
        assertFalse(Files.exists(outsideProps));
    }

    /** The artifactId lands in the settings an extension writes: a line break in it would add lines. */
    @Test
    void anArtifactIdWithLineBreaksAddsNoLine(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("pom.xml"), POM.replace("demo", "x&#10;[core]&#10;evil=1&#10;#"));

        ExtensionEditor.edit(dir, List.of("pool-mansart"), true, "1.2.3", new RecordingReporter());

        String properties = Files.readString(dir.resolve("src/main/resources/vidocq.properties"));
        assertTrue(properties.lines().noneMatch(l -> l.startsWith("[core]") || l.startsWith("evil")), properties);
    }

    @Test
    void aFolderNameThatIsNoPackageIsNotOpened(@TempDir Path dir) throws IOException {
        Path resources = dir.resolve("db/migration");
        Files.writeString(Files.createDirectories(resources.resolve("ok")).resolve("V1.sql"), "x");
        Files.writeString(Files.createDirectories(resources.resolve("x\nopens evil;\n#")).resolve("V1.sql"), "x");
        Files.writeString(Files.createDirectories(resources.resolve("a-b")).resolve("V1.sql"), "x");

        assertEquals(List.of("db.migration.ok"), ResourcePackages.below(dir, "db.migration"));
    }

    @Test
    void aDirectiveWithALineBreakIsRefused() {
        List<String> directives = List.of("opens a.b\nrequires evil");
        assertThrows(IllegalArgumentException.class, () -> ModuleInfoEditor.add("module a {\n}\n", "x", directives));
    }
}
