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

import io.vidocq.runtime.spi.resource.ResourceDefinitionFile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The test layer's directory: the test output over the main output, as {@code --patch-module} orders them, merged
 * into the one directory the Vauban layer maps to the application's module.
 */
@DisplayName("TestLayerDirectory — the main and test outputs as one module directory")
class TestLayerDirectoryTest {

    /** The last modification of the files of the first round; each later round is one second after it. */
    private static final Instant ROUNDS_START = Instant.parse("2026-01-01T00:00:00Z");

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

    /**
     * A services file is the union of the roots': the test compilation writes one with its own providers only (the
     * provider of a test package without main beans), which must not hide the main providers.
     */
    @Test
    @DisplayName("a services file holds the providers of every root, the first root's first")
    void aServicesFileHoldsTheProvidersOfEveryRoot() throws IOException {
        String services = "META-INF/services/io.vidocq.jakartaee.vauban.api.VaubanComponentProvider";
        write(dir.resolve("main"), services, "# main\ncom.acme._VaubanComponents\ncom.acme.shared.P\n");
        write(dir.resolve("test"), services, "com.acme.lonely._VaubanComponents\ncom.acme.shared.P");

        var target = TestLayerDirectory.merge(List.of(dir.resolve("test"), dir.resolve("main")), dir.resolve("merged"));

        assertEquals("com.acme.lonely._VaubanComponents\ncom.acme.shared.P\ncom.acme._VaubanComponents\n",
                Files.readString(target.resolve(services)));
    }

    @Test
    @DisplayName("the Foy class indexes of both roots are joined, the test output's first")
    void theFoyClassIndexesOfBothRootsAreJoined() throws IOException {
        // Each compilation indexes its own classes: the test output's index alone hid the application's classes from
        // a @HandlesTypes initializer, such as cassini-servlet's (BUG-20261210-123).
        write(dir.resolve("main"), "META-INF/foy/class-index.list", "# foy class index v1\napp.Api|x|\n");
        write(dir.resolve("test"), "META-INF/foy/class-index.list", "# foy class index v1\napp.ApiTest|y|");

        var target = TestLayerDirectory.merge(List.of(dir.resolve("test"), dir.resolve("main")), dir.resolve("merged"));

        assertEquals("# foy class index v1\napp.ApiTest|y|\n# foy class index v1\napp.Api|x|\n",
                Files.readString(target.resolve("META-INF/foy/class-index.list")));
    }

    @Test
    @DisplayName("the data sources of the application stay when a test class declares one")
    void theDataSourcesOfBothRootsAreJoined() throws IOException {
        for (String file : List.of("META-INF/vidocq/datasources.list", "META-INF/vidocq/jndi-links.properties")) {
            write(dir.resolve("main"), file, "app\n");
            write(dir.resolve("test"), file, "test\n");

            var target = TestLayerDirectory.merge(List.of(dir.resolve("test"), dir.resolve("main")), dir.resolve("merged"));

            assertEquals("test\napp\n", Files.readString(target.resolve(file)), file);
        }
    }

    @Test
    @DisplayName("the resource definitions of both roots are merged into one file")
    void theResourceDefinitionsOfBothRootsAreMerged() throws IOException {
        String path = "META-INF/vidocq/resource-definitions/datasource.properties";
        write(dir.resolve("main"), path,
                "0.type=datasource\n0.name=java:app/ds1\n0.origin=main\nend=1\n");
        write(dir.resolve("test"), path,
                "0.type=datasource\n0.name=java:app/ds2\n0.origin=test\nend=1\n");

        var target = TestLayerDirectory.merge(List.of(dir.resolve("test"), dir.resolve("main")), dir.resolve("merged"));

        try (var in = Files.newInputStream(target.resolve(path))) {
            var definitions = ResourceDefinitionFile.read(in);
            assertEquals(2, definitions.size());
            assertTrue(definitions.stream().anyMatch(d -> d.name().equals("java:app/ds1")));
            assertTrue(definitions.stream().anyMatch(d -> d.name().equals("java:app/ds2")));
        }
    }

    @Test
    @DisplayName("a truncated resource definitions file names itself")
    void aTruncatedResourceDefinitionsFileNamesItself() throws IOException {
        String path = "META-INF/vidocq/resource-definitions/datasource.properties";
        write(dir.resolve("main"), path, "0.type=datasource\n0.name=java:app/ds1\n0.origin=main\n");

        var roots = List.of(dir.resolve("main"));
        var merged = dir.resolve("merged");
        String message = assertThrows(IllegalStateException.class,
                () -> TestLayerDirectory.merge(roots, merged)).getMessage();

        assertTrue(message.contains(dir.resolve("main").resolve(path).toString()), message);
    }

    @Test
    @DisplayName("the same resource definition in both roots counts once")
    void theSameResourceDefinitionInBothRootsCountsOnce() throws IOException {
        String path = "META-INF/vidocq/resource-definitions/datasource.properties";
        String definition = "0.type=datasource\n0.name=java:app/ds1\n0.origin=same\nend=1\n";
        write(dir.resolve("main"), path, definition);
        write(dir.resolve("test"), path, definition);

        var target = TestLayerDirectory.merge(List.of(dir.resolve("test"), dir.resolve("main")), dir.resolve("merged"));

        try (var in = Files.newInputStream(target.resolve(path))) {
            var definitions = ResourceDefinitionFile.read(in);
            assertEquals(1, definitions.size());
            assertEquals("java:app/ds1", definitions.getFirst().name());
        }
    }

    @Test
    @DisplayName("services files and the Foy class index of the same roots are merged each its own way")
    void servicesAndClassIndexMergeEachItsOwnWay() throws IOException {
        String services = "META-INF/services/io.vidocq.jakartaee.cassini.spi.gen.ApplicationDescriptor";
        String index = "META-INF/foy/class-index.list";
        write(dir.resolve("main"), services, "app.Api$$CassiniApplication\n");
        write(dir.resolve("main"), index, "app.Api|x|\n");
        write(dir.resolve("test"), services, "app.Api$$CassiniApplication\n");
        write(dir.resolve("test"), index, "app.ApiTest|y|\n");
        write(dir.resolve("test"), "app/Kept.class", "test");
        write(dir.resolve("main"), "app/Kept.class", "main");

        var target = TestLayerDirectory.merge(List.of(dir.resolve("test"), dir.resolve("main")), dir.resolve("merged"));

        assertEquals("app.Api$$CassiniApplication\n", Files.readString(target.resolve(services)));
        assertEquals("app.ApiTest|y|\napp.Api|x|\n", Files.readString(target.resolve(index)));
        assertEquals("test", Files.readString(target.resolve("app/Kept.class")));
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
        var merged = merges.getFirst().get();
        for (var merge : merges) {
            assertEquals(merged, merge.get());
        }

        try (var files = Files.list(merged.resolve("p"))) {
            assertEquals(200, files.count());
        }
        for (int i = 0; i < 200; i++) {
            assertEquals("content " + i, Files.readString(merged.resolve("p/C" + i + ".class")));
        }
    }

    @Test
    @DisplayName("concurrent merges over an out-of-date directory all succeed, on one whole directory")
    void concurrentMergesOverAnOutOfDateDirectoryAllSucceed() throws Exception {
        var roots = List.of(dir.resolve("main"));
        var target = dir.resolve("merged");
        for (int round = 0; round < 30; round++) {
            for (int i = 0; i < 20; i++) {
                write(dir.resolve("main"), "p/C" + i + ".class", "round " + round + " content " + i);
                // A compiler that rewrites a class does it later than the merge that read it, but this loop writes
                // faster than the file system's clock moves: the rounds from 10 to 19 have files of one size, and
                // two of them in one tick had one stamp, so the second reused the first's merge (BUG-20261215-02).
                Files.setLastModifiedTime(dir.resolve("main").resolve("p/C" + i + ".class"),
                        FileTime.from(ROUNDS_START.plusSeconds(round)));
            }
            var merges = new ArrayList<Future<Path>>();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 4; i++) {
                    merges.add(executor.submit((Callable<Path>) () -> TestLayerDirectory.merge(roots, target)));
                }
            }
            var merged = merges.getFirst().get();
            for (var merge : merges) {
                assertEquals(merged, merge.get());
            }
            for (int i = 0; i < 20; i++) {
                assertEquals("round " + round + " content " + i,
                        Files.readString(merged.resolve("p/C" + i + ".class")));
            }
        }
    }

    @Test
    @DisplayName("a merged directory in use is never replaced by a later merge of changed roots")
    void aDirectoryInUseIsNeverReplaced() throws IOException {
        write(dir.resolve("main"), "a/A.class", "first");
        var roots = List.of(dir.resolve("main"));
        var first = TestLayerDirectory.merge(roots, dir.resolve("merged"));
        write(dir.resolve("main"), "a/A.class", "second, longer");

        var second = TestLayerDirectory.merge(roots, dir.resolve("merged"));

        assertEquals("first", Files.readString(first.resolve("a/A.class")));
        assertEquals("second, longer", Files.readString(second.resolve("a/A.class")));
    }

    @Test
    @DisplayName("a merge no run used for an hour is deleted by the next merge, a recent one is kept")
    void aMergeUnusedForAnHourIsDeleted() throws IOException {
        var roots = List.of(dir.resolve("main"));
        write(dir.resolve("main"), "a/A.class", "first");
        var old = TestLayerDirectory.merge(roots, dir.resolve("merged"));
        write(dir.resolve("main"), "a/A.class", "second, longer");
        var recent = TestLayerDirectory.merge(roots, dir.resolve("merged"));
        Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.fromMillis(
                System.currentTimeMillis() - TestLayerDirectory.STALE.toMillis() - 60_000L));
        write(dir.resolve("main"), "a/A.class", "third, longer still");

        TestLayerDirectory.merge(roots, dir.resolve("merged"));

        assertFalse(Files.exists(old));
        assertTrue(Files.exists(recent.resolve("a/A.class")));
    }

    private static void write(Path root, String relative, String content) throws IOException {
        var file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
