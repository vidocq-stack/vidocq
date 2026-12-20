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
package io.vidocq.runtime.core.config.sources;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BUG-20261204-30: where {@link ExternalFileConfigSource} finds the external {@code vidocq.properties}. */
class ExternalFileConfigSourceTest {

    @TempDir
    Path root;

    private final Map<String, String> system = new HashMap<>();
    private final Map<String, String> environment = new HashMap<>();

    @BeforeEach
    void aJavaHomeWithoutAFile() {
        system.put("java.home", root.resolve("jdk").toString());
    }

    @Test
    void theSystemPropertyWinsThenTheEnvironmentThenTheWorkingDirectory() throws IOException {
        Path working = file("conf");
        assertEquals(working, locate());
        Path fromEnvironment = file("env");
        environment.put("VIDOCQ_CONFIG_DIR", fromEnvironment.getParent().toString());
        assertEquals(fromEnvironment, locate());
        Path fromSystem = file("sys");
        system.put("vidocq.config.dir", fromSystem.getParent().toString());
        assertEquals(fromSystem, locate());
        Path named = Files.writeString(root.resolve("staging.properties"), "k=v");
        system.put("vidocq.config.file", named.toString());
        assertEquals(named, locate());
    }

    /**
     * The {@code conf/} of the JDK the application runs on is not the application's: whoever can write there would
     * change every key of every application started on that JDK (BUG-20261221-46).
     */
    @Test
    void theConfDirectoryOfTheJdkIsNotRead() throws IOException {
        file("jdk/conf");
        assertNull(locate());
        Path working = file("conf");
        assertEquals(working, locate());
    }

    /** The runtime refuses to start on it (BUG-20261205-20): the other places are not searched either way. */
    @Test
    void aNamedFileThatDoesNotExistGivesNone() throws IOException {
        file("conf");
        system.put("vidocq.config.file", root.resolve("missing.properties").toString());
        assertNull(locate());
    }

    @Test
    void aNamedDirectoryWithoutAFileGivesNone() throws IOException {
        file("conf");
        environment.put("VIDOCQ_CONFIG_DIR", root.resolve("nowhere").toString());
        assertNull(locate());
    }

    @Test
    void aBlankDirectoryIsNotSet() throws IOException {
        Path working = file("conf");
        system.put("vidocq.config.dir", " ");
        environment.put("VIDOCQ_CONFIG_DIR", "");
        assertEquals(working, locate());
    }

    @Test
    void holdsTheKeysOfTheFileAtOrdinal250() throws IOException {
        Path file = file("conf");
        ExternalFileConfigSource source = new ExternalFileConfigSource(file);
        assertEquals("ExternalFile(" + file + ")", source.getName());
        assertEquals(250, source.getOrdinal());
        assertEquals("v", source.getValue("k"));
        assertNull(source.getValue("other"));
        assertEquals(Set.of("k"), source.getPropertyNames());
        assertEquals(Map.of("k", "v"), source.getProperties());
    }

    @Test
    void isEmptyWithoutAFile() {
        ExternalFileConfigSource source = new ExternalFileConfigSource(null);
        assertEquals("ExternalFile(absent)", source.getName());
        assertNull(source.getValue("k"));
        assertTrue(source.getProperties().isEmpty());
    }

    private Path locate() {
        return ExternalFileConfigSource.locate(system::get, environment::get, root);
    }

    private Path file(String directory) throws IOException {
        Path file = Files.createDirectories(root.resolve(directory)).resolve("vidocq.properties");
        return Files.writeString(file, "k=v");
    }
}
