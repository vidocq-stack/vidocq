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
package io.vidocq.runtime.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The test layer's directory: the test output over the main output, as {@code --patch-module} orders them, merged
 * into the one directory the Vauban layer maps to the application's module.
 */
@DisplayName("TestLayerDirectory — the main and test outputs as one module directory")
class TestLayerDirectoryTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("the first root wins on the same path")
    void theFirstRootWinsOnTheSamePath() throws IOException {
        write(dir.resolve("main"), "META-INF/vauban-beans.list", "main");
        write(dir.resolve("test"), "META-INF/vauban-beans.list", "test+main");

        var target = TestLayerDirectory.merge(List.of(dir.resolve("test"), dir.resolve("main")), dir.resolve("merged"));

        assertEquals("test+main", Files.readString(target.resolve("META-INF/vauban-beans.list")));
    }

    @Test
    @DisplayName("the files of both roots are there")
    void theFilesOfBothRootsAreThere() throws IOException {
        write(dir.resolve("main"), "a/A.class", "A");
        write(dir.resolve("test"), "b/BTest.class", "BTest");

        var target = TestLayerDirectory.merge(List.of(dir.resolve("test"), dir.resolve("main")), dir.resolve("merged"));

        assertEquals("A", Files.readString(target.resolve("a/A.class")));
        assertEquals("BTest", Files.readString(target.resolve("b/BTest.class")));
    }

    @Test
    @DisplayName("a root that does not exist is skipped")
    void aMissingRootIsSkipped() throws IOException {
        write(dir.resolve("main"), "a/A.class", "A");

        var target = TestLayerDirectory.merge(List.of(dir.resolve("absent"), dir.resolve("main")),
                dir.resolve("merged"));

        assertEquals("A", Files.readString(target.resolve("a/A.class")));
    }

    @Test
    @DisplayName("unchanged roots are not copied again")
    void unchangedRootsAreNotCopiedAgain() throws IOException {
        write(dir.resolve("main"), "a/A.class", "A");
        var roots = List.of(dir.resolve("main"));
        var target = TestLayerDirectory.merge(roots, dir.resolve("merged"));
        var copied = target.resolve("a/A.class");
        Files.setLastModifiedTime(copied, java.nio.file.attribute.FileTime.fromMillis(1_000_000L));

        TestLayerDirectory.merge(roots, dir.resolve("merged"));

        assertEquals(1_000_000L, Files.getLastModifiedTime(copied).toMillis());
    }

    @Test
    @DisplayName("a file removed from a root disappears from the merged directory")
    void aFileRemovedFromARootDisappears() throws IOException {
        write(dir.resolve("main"), "a/A.class", "A");
        write(dir.resolve("main"), "a/Old.class", "Old");
        var roots = List.of(dir.resolve("main"));
        TestLayerDirectory.merge(roots, dir.resolve("merged"));
        Files.delete(dir.resolve("main/a/Old.class"));

        var target = TestLayerDirectory.merge(roots, dir.resolve("merged"));

        assertFalse(Files.exists(target.resolve("a/Old.class")));
        assertTrue(Files.exists(target.resolve("a/A.class")));
    }

    @Test
    @DisplayName("concurrent merges into the same directory leave a whole directory")
    void concurrentMergesLeaveAWholeDirectory() throws Exception {
        for (int i = 0; i < 200; i++) {
            write(dir.resolve("main"), "p/C" + i + ".class", "content " + i);
        }
        var roots = List.of(dir.resolve("main"));
        var target = dir.resolve("merged");
        var merges = new ArrayList<Future<Path>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 4; i++) {
                merges.add(executor.submit((Callable<Path>) () -> TestLayerDirectory.merge(roots, target)));
            }
        }
        for (var merge : merges) {
            assertEquals(target, merge.get());
        }

        try (var files = Files.list(target.resolve("p"))) {
            assertEquals(200, files.count());
        }
        for (int i = 0; i < 200; i++) {
            assertEquals("content " + i, Files.readString(target.resolve("p/C" + i + ".class")));
        }
    }

    private static void write(Path root, String relative, String content) throws IOException {
        var file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
