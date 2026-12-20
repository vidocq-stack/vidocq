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
package io.vidocq.runtime.extensions.essentials.migration.vdsmlt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Where the scripts are found: a directory, a jar, the files an application layer lists. */
class ScriptLocationsTest {

    private static final List<String> DEFAULT = List.of("classpath:db/migration");

    @TempDir
    Path dir;

    @Test
    void scriptsInADirectoryOfTheClassPathAreFoundInVersionOrder() throws Exception {
        Path root = files(Map.of(
                "db/migration/V10__ten.sql", "SELECT 10",
                "db/migration/V2__two.sql", "SELECT 2",
                "db/migration/V1__one.sql", "SELECT 1",
                "db/migration/README.md", "# not a script"));

        List<Script> found = ScriptLocations.find(DEFAULT, false, null, loader(root));

        assertEquals(List.of("1", "2", "10"), found.stream().map(Script::version).toList());
        assertEquals("SELECT 2", found.get(1).text());
        assertEquals("V2__two.sql", found.get(1).path());
    }

    @Test
    void subFoldersAreReadAtAnyDepthAndKeepTheirRelativePath() throws Exception {
        Path root = files(Map.of(
                "db/migration/V1__one.sql", "SELECT 1",
                "db/migration/v2/V2__two.sql", "SELECT 2",
                "db/migration/v3/deeper/V3__three.sql", "SELECT 3"));

        List<Script> found = ScriptLocations.find(DEFAULT, false, null, loader(root));

        assertEquals(List.of("V1__one.sql", "v2/V2__two.sql", "v3/deeper/V3__three.sql"),
                found.stream().map(Script::path).toList());
    }

    @Test
    void aBarePathMeansClasspath() throws Exception {
        Path root = files(Map.of("db/other/V1__one.sql", "SELECT 1"));

        List<Script> found = ScriptLocations.find(List.of("db/other", "classpath:/db/none/"), false, null,
                loader(root));

        assertEquals(List.of("1"), found.stream().map(Script::version).toList());
    }

    @Test
    void scriptsInAJarAreFound() throws Exception {
        Path jar = dir.resolve("app.jar");
        try (OutputStream file = Files.newOutputStream(jar); JarOutputStream zip = new JarOutputStream(file)) {
            for (String directory : List.of("db/", "db/migration/", "db/migration/v2/")) {
                zip.putNextEntry(new JarEntry(directory));
            }
            put(zip, "db/migration/V1__one.sql", "SELECT 1");
            put(zip, "db/migration/v2/V2__two.sql", "SELECT 2");
            put(zip, "db/migration/notes.txt", "ignored");
        }

        List<Script> found = ScriptLocations.find(DEFAULT, false, null,
                new URLClassLoader(new URL[]{jar.toUri().toURL()}, null));

        assertEquals(List.of("V1__one.sql", "v2/V2__two.sql"), found.stream().map(Script::path).toList());
        assertEquals("SELECT 2", found.get(1).text());
    }

    @Test
    void theFilesAnApplicationLayerListsAreReadByNameThroughTheLoader() {
        Map<String, String> served = Map.of(
                "db/migration/V2__two.sql", "SELECT 2",
                "db/migration/V1__one.sql", "SELECT 1",
                "db/migration/sub/V3__three.sql", "SELECT 3",
                "db/migration/notes.txt", "not read");
        Function<String, List<String>> lister = directory -> directory.equals("db/migration")
                ? List.copyOf(served.keySet()) : List.of();

        List<Script> found = ScriptLocations.find(DEFAULT, false, lister, new ServingLoader(served));

        assertEquals(List.of("V1__one.sql", "V2__two.sql", "sub/V3__three.sql"),
                found.stream().map(Script::path).toList());
        assertEquals("SELECT 3", found.get(2).text());
    }

    @Test
    void aLocationOtherThanClasspathStopsTheStart() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> ScriptLocations.find(List.of("filesystem:src/main/sql"), false, null, loader(dir)));

        assertTrue(e.getMessage().contains("filesystem:src/main/sql"), e.getMessage());
        assertTrue(e.getMessage().contains("classpath: locations only"), e.getMessage());
    }

    @Test
    void twoScriptsWithTheSameVersionStopTheStartNamingBoth() throws Exception {
        Path root = files(Map.of(
                "db/migration/V1__one.sql", "SELECT 1",
                "db/migration/v1/V1_0__again.sql", "SELECT 1"));

        var e = assertThrows(IllegalStateException.class,
                () -> ScriptLocations.find(DEFAULT, false, null, loader(root)));

        assertTrue(e.getMessage().contains("V1__one.sql"), e.getMessage());
        assertTrue(e.getMessage().contains("v1/V1_0__again.sql"), e.getMessage());
    }

    @Test
    void aSqlFileWithAnotherNameStopsTheStartNamingIt() throws Exception {
        Path root = files(Map.of("db/migration/V1_init.sql", "SELECT 1"));

        var e = assertThrows(IllegalArgumentException.class,
                () -> ScriptLocations.find(DEFAULT, false, null, loader(root)));

        assertTrue(e.getMessage().contains("V1_init.sql"), e.getMessage());
    }

    @Test
    void aScriptThatCannotBeSplitStopsTheStartNamingItsFile() throws Exception {
        Path root = files(Map.of("db/migration/v1/V1__one.sql", "/* a path: src/*.sql */\nCREATE TABLE a(id INT);"));

        var e = assertThrows(IllegalArgumentException.class,
                () -> ScriptLocations.find(DEFAULT, false, null, loader(root)));

        assertTrue(e.getMessage().contains("v1/V1__one.sql"), e.getMessage());
        assertTrue(e.getMessage().contains("block comment opened at line 1"), e.getMessage());
    }

    @Test
    void aByteOrderMarkIsNotPartOfTheText() throws Exception {
        Path root = files(Map.of("db/migration/V1__one.sql", "\uFEFFSELECT 1"));

        List<Script> found = ScriptLocations.find(DEFAULT, false, null, loader(root));

        assertEquals("SELECT 1", found.getFirst().text());
    }

    @Test
    void anEmptyLocationIsRefusedWhenMissingLocationsFailAndFineOtherwise() throws Exception {
        Path root = files(Map.of("db/migration/README.md", "# nothing to run"));

        assertEquals(List.of(), ScriptLocations.find(DEFAULT, false, null, loader(root)));
        var e = assertThrows(IllegalStateException.class,
                () -> ScriptLocations.find(DEFAULT, true, null, loader(root)));
        assertTrue(e.getMessage().contains("classpath:db/migration"), e.getMessage());
        assertTrue(e.getMessage().contains("no .sql"), e.getMessage());
    }

    @Test
    void aLocationNobodyHasIsRefusedWhenMissingLocationsFailToo() {
        assertEquals(List.of(), ScriptLocations.find(DEFAULT, false, null, loader(dir)));
        assertThrows(IllegalStateException.class, () -> ScriptLocations.find(DEFAULT, true, null, loader(dir)));
        assertThrows(IllegalStateException.class,
                () -> ScriptLocations.find(DEFAULT, true, directory -> List.of(), new ServingLoader(Map.of())));
    }

    /** The JDK's own packages are listed through {@code jrt:}: the scan walks them as it walks a directory. */
    @Test
    void aJrtDirectoryIsWalked() {
        assertEquals(List.of(), ScriptLocations.find(List.of("classpath:java/util/jar"), false, null,
                ClassLoader.getSystemClassLoader()));
    }

    private Path files(Map<String, String> files) throws IOException {
        Path root = Files.createDirectories(dir.resolve("root-" + System.nanoTime()));
        for (var file : files.entrySet()) {
            Path target = root.resolve(file.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue(), StandardCharsets.UTF_8);
        }
        return root;
    }

    private static ClassLoader loader(Path root) {
        try {
            return new URLClassLoader(new URL[]{root.toUri().toURL()}, null);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void put(JarOutputStream zip, String name, String text) throws IOException {
        zip.putNextEntry(new JarEntry(name));
        zip.write(text.getBytes(StandardCharsets.UTF_8));
    }
}
