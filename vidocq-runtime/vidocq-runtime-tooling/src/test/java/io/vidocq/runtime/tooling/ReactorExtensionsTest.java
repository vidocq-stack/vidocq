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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The tests that read the extensions from the disk see the projects of the reactor only: a checkout built before a
 * folder moved keeps the old folder, with its {@code target/}, its flattened pom and its IDE files, as git ignores them
 * (after Vidocq/vidocq#1480, {@code vidocq-runtime-extensions-jakartaee-web/}).
 */
class ReactorExtensionsTest {

    @TempDir
    Path extensions;

    @Test
    void theProjectsAreThoseTheirGroupListsAndThatHaveAPom() throws IOException {
        Path group = group("vidocq-runtime-extensions-jakartaee", "vidocq-runtime-mansart-data-extension");
        project(group, "vidocq-runtime-mansart-data-extension");
        leftover(group.resolve("vidocq-runtime-old-extension"));
        project(group, "vidocq-runtime-unlisted-extension");
        Path old = extensions.resolve("vidocq-runtime-extensions-jakartaee-web");
        leftover(old.resolve("vidocq-runtime-mansart-data-extension"));

        assertEquals(List.of(group.resolve("vidocq-runtime-mansart-data-extension")),
                ReactorExtensions.projects(extensions));
        assertEquals(group.resolve("vidocq-runtime-mansart-data-extension"),
                ReactorExtensions.project(extensions, "vidocq-runtime-mansart-data-extension"));
    }

    @Test
    void aNameNoProjectHasIsReported() throws IOException {
        Path old = extensions.resolve("vidocq-runtime-extensions-jakartaee-web");
        leftover(old.resolve("vidocq-runtime-mansart-data-extension"));

        AssertionError e = assertThrows(AssertionError.class,
                () -> ReactorExtensions.project(extensions, "vidocq-runtime-mansart-data-extension"));
        assertEquals("vidocq-runtime-mansart-data-extension is no project of the reactor under " + extensions,
                e.getMessage());
    }

    private Path group(String name, String... projects) throws IOException {
        Path group = Files.createDirectories(extensions.resolve(name));
        StringBuilder pom = new StringBuilder("<project><modules>");
        for (String project : projects) {
            pom.append("<module>").append(project).append("</module>");
        }
        Files.writeString(group.resolve("pom.xml"), pom.append("</modules></project>"));
        return group;
    }

    private static void project(Path group, String name) throws IOException {
        Path project = Files.createDirectories(group.resolve(name).resolve("src/main/java"));
        Files.writeString(group.resolve(name).resolve("pom.xml"), "<project/>");
        Files.writeString(project.resolve("module-info.java"), "module a {}");
    }

    /** What a build before the move leaves behind: no pom, only what git ignores. */
    private static void leftover(Path folder) throws IOException {
        Files.createDirectories(folder.resolve("target/classes"));
        Files.createDirectories(folder.resolve("src/main"));
        Files.writeString(folder.resolve(".flattened-pom.xml"), "<project/>");
        Files.writeString(folder.resolve(".project"), "<projectDescription/>");
    }
}
