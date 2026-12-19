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
import static org.junit.jupiter.api.Assertions.assertNull;

class MavenWrapperTest {

    @Test
    void theWrapperOfTheProjectDirectoryIsFound(@TempDir Path dir) throws IOException {
        Path wrapper = Files.createFile(dir.resolve("mvnw"));
        assertEquals(wrapper.toAbsolutePath(), MavenWrapper.find(dir, "mvnw"));
    }

    @Test
    void theWrapperAtTheTopOfTheReactorIsFound(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("pom.xml"), "<project/>");
        Path wrapper = Files.createFile(dir.resolve("mvnw"));
        Path group = Files.createDirectories(dir.resolve("group"));
        Files.writeString(group.resolve("pom.xml"), "<project/>");
        Path module = Files.createDirectories(group.resolve("app"));
        Files.writeString(module.resolve("pom.xml"), "<project/>");
        assertEquals(wrapper.toAbsolutePath(), MavenWrapper.find(module, "mvnw"));
    }

    /** A wrapper above the reactor, in a directory that is not a project, belongs to someone else. */
    @Test
    void aWrapperAboveTheProjectIsNotLookedFor(@TempDir Path dir) throws IOException {
        Files.createFile(dir.resolve("mvnw"));
        Path app = Files.createDirectories(dir.resolve("a").resolve("app"));
        Files.writeString(app.resolve("pom.xml"), "<project/>");
        assertNull(MavenWrapper.find(app, "mvnw"));
        assertEquals(List.of(app.toAbsolutePath()), MavenWrapper.roots(app));
    }
}
