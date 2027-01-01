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
package io.vidocq.runtime.cli.ext;

import io.vidocq.runtime.tooling.PomDependencies;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionCacheTest {

    private static final ExtensionCache.Fingerprint FP =
            new ExtensionCache.Fingerprint(Path.of("/m2/a-1.0-SNAPSHOT.jar"), 10, 1000);

    private static final ProjectExtensions.Installed CASSINI = new ProjectExtensions.Installed(
            "rest-cassini",
            new ResolvedArtifact("io.vidocq.runtime.extensions.jakartaee",
                    "vidocq-runtime-cassini-rest-extension", "0.4.0",
                    Path.of("/m2/cassini-0.4.0.jar")),
            true);

    @TempDir
    Path dir;

    @Test
    void entrySurvivesARoundTrip() {
        var entry = new ExtensionCache.Entry("abc", List.of(FP), List.of(CASSINI), List.of(), true);

        assertEquals(Optional.of(entry), ExtensionCache.read(ExtensionCache.write(entry)));
    }

    @Test
    void theJarsThatDescribeKeysSurviveARoundTripInTheirOrder() {
        var entry = new ExtensionCache.Entry("abc", List.of(FP), List.of(CASSINI),
                List.of(Path.of("/m2/b-1.0.jar"), Path.of("/m2/a=1|0.jar")), true);

        String text = ExtensionCache.write(entry);

        assertTrue(text.endsWith("keyFiles=2\nkeyFile=/m2/b-1.0.jar\nkeyFile=/m2/a=1|0.jar\n"), text);
        assertEquals(Optional.of(entry), ExtensionCache.read(text));
    }

    @Test
    void anEntryWithNoSuchJarSaysSo() {
        var entry = new ExtensionCache.Entry("abc", List.of(), List.of(CASSINI), List.of(), true);

        assertTrue(ExtensionCache.write(entry).endsWith("keyFiles=0\n"), ExtensionCache.write(entry));
        assertEquals(Optional.of(entry), ExtensionCache.read(ExtensionCache.write(entry)));
    }

    /** A cache written before the jars were recorded says nothing of them: the project is resolved again, once. */
    @Test
    void aCacheOfAnEarlierVersionIsAMiss() {
        String earlier = """
                pomHash=abc
                snapshot=10|1000|/m2/a-1.0-SNAPSHOT.jar
                extension=rest-cassini|true|g|a|0.4.0|/m2/cassini-0.4.0.jar
                """;

        assertTrue(ExtensionCache.read(earlier).isEmpty());
        assertTrue(ExtensionCache.read(earlier + "keyFiles=0\n").isEmpty(), "up to 0.5.0: without the runtime");
        assertTrue(ExtensionCache.read(earlier + "runtimeCore=false\nkeyFiles=0\n").isEmpty(),
                "up to 1.0.0-RC1: without the format, the extensions without the SPI left out (BUG-20270101-55)");
        assertTrue(ExtensionCache.read("format=2\n" + earlier + "runtimeCore=false\nkeyFiles=0\n").isPresent());
    }

    /** Vidocq/vidocq#809: a cache a CLI up to 0.4.0 wrote names the extensions by their former ids. */
    @Test
    void aCachedFormerIdIsReadAsTheNewOne() {
        var entry = ExtensionCache.read("""
                format=2
                pomHash=abc
                extension=knock-health|true|g|a|0.4.0|/m2/knock-0.4.0.jar
                extension=acme-extension|true|com.acme|acme-extension|1.0|/m2/acme-1.0.jar
                runtimeCore=true
                keyFiles=0
                """).orElseThrow();

        assertEquals(List.of("health-knock", "acme-extension"),
                entry.extensions().stream().map(ProjectExtensions.Installed::id).toList());
    }

    @Test
    void aCountThatDoesNotMatchTheJarsIsAMiss() {
        assertTrue(ExtensionCache.read("format=2\npomHash=abc\nruntimeCore=true\nkeyFiles=2\nkeyFile=/m2/a.jar\n").isEmpty());
        assertTrue(ExtensionCache.read("format=2\npomHash=abc\nruntimeCore=true\nkeyFiles=0\nkeyFile=/m2/a.jar\n").isEmpty());
        assertTrue(ExtensionCache.read("format=2\npomHash=abc\nruntimeCore=true\nkeyFiles=two\n").isEmpty());
        assertTrue(ExtensionCache.read("format=2\npomHash=abc\nruntimeCore=true\nkeyFile=/m2/a.jar\n").isEmpty());
        assertEquals(Optional.of(new ExtensionCache.Entry("abc", List.of(), List.of(), List.of(Path.of("/m2/a.jar")), true)),
                ExtensionCache.read("format=2\npomHash=abc\nruntimeCore=true\nkeyFiles=1\nkeyFile=/m2/a.jar\n"));
    }

    @Test
    void unreadableTextIsAMiss() {
        assertTrue(ExtensionCache.read("garbage\n").isEmpty());
        assertTrue(ExtensionCache.read("").isEmpty());
    }

    @Test
    void releaseOnlyEntryIsDefinitive() {
        var entry = new ExtensionCache.Entry("abc", List.of(), List.of(CASSINI), List.of(), true);

        assertTrue(ExtensionCache.isValid(entry, "abc", file -> null));
    }

    @Test
    void changedPomInvalidates() {
        var entry = new ExtensionCache.Entry("abc", List.of(), List.of(CASSINI), List.of(), true);

        assertFalse(ExtensionCache.isValid(entry, "def", file -> null));
    }

    @Test
    void snapshotIsValidOnlyWhileItsLocalFileIsUnchanged() {
        var entry = new ExtensionCache.Entry("abc", List.of(FP), List.of(CASSINI), List.of(), true);

        assertTrue(ExtensionCache.isValid(entry, "abc", file -> FP));
        assertFalse(ExtensionCache.isValid(entry, "abc",
                file -> new ExtensionCache.Fingerprint(file, 10, 2000)));
        assertFalse(ExtensionCache.isValid(entry, "abc",
                file -> new ExtensionCache.Fingerprint(file, 11, 1000)));
        assertFalse(ExtensionCache.isValid(entry, "abc", file -> null));
    }

    @Test
    void fingerprintsEverySnapshotJarAndPomButNoRelease() throws IOException {
        Path repo = dir.resolve("repository");
        Path snapJar = artifact(repo, "com.acme", "lib", "1.0-SNAPSHOT");
        Path relJar = artifact(repo, "com.acme", "rel", "1.0");

        List<Path> files = ExtensionCache.snapshotFiles(List.of(
                new ResolvedArtifact("com.acme", "lib", "1.0-SNAPSHOT", snapJar),
                new ResolvedArtifact("com.acme", "rel", "1.0", relJar)), Optional.empty());

        assertEquals(List.of(snapJar, snapJar.resolveSibling("lib-1.0-SNAPSHOT.pom")), files);
    }

    @Test
    void fingerprintsASnapshotParentPomFoundInTheLocalRepository() throws IOException {
        Path repo = dir.resolve("repository");
        Path jar = artifact(repo, "io.vidocq.runtime", "vidocq-runtime-core", "0.4.0");
        var parent = new PomDependencies.Parent("com.acme", "parent", "2.0-SNAPSHOT");

        List<Path> files = ExtensionCache.snapshotFiles(List.of(
                new ResolvedArtifact("io.vidocq.runtime", "vidocq-runtime-core", "0.4.0", jar)),
                Optional.of(parent));

        assertEquals(List.of(repo.resolve("com/acme/parent/2.0-SNAPSHOT/parent-2.0-SNAPSHOT.pom")), files);
    }

    /** Vidocq/vidocq#339: from 0.4.0 the application parent takes every Vidocq version from the BOM it imports. */
    @Test
    void fingerprintsTheBomASnapshotApplicationParentImports() throws IOException {
        Path repo = dir.resolve("repository");
        Path jar = artifact(repo, "io.vidocq.runtime", "vidocq-runtime-core", "0.4.0");
        var parent = new PomDependencies.Parent("io.vidocq.runtime", "vidocq-runtime-parent", "0.4.0-SNAPSHOT");

        List<Path> files = ExtensionCache.snapshotFiles(List.of(
                new ResolvedArtifact("io.vidocq.runtime", "vidocq-runtime-core", "0.4.0", jar)),
                Optional.of(parent));

        assertEquals(List.of(
                repo.resolve("io/vidocq/runtime/vidocq-runtime-parent/0.4.0-SNAPSHOT/vidocq-runtime-parent-0.4.0-SNAPSHOT.pom"),
                repo.resolve("io/vidocq/runtime/vidocq-runtime-bom/0.4.0-SNAPSHOT/vidocq-runtime-bom-0.4.0-SNAPSHOT.pom")),
                files);
    }

    @Test
    void timestampedSnapshotIsFingerprintedAndLocatesTheRepository() throws IOException {
        Path repo = dir.resolve("repository");
        Path versionDir = repo.resolve("com/acme/lib/1.0-SNAPSHOT");
        Files.createDirectories(versionDir);
        Path jar = Files.writeString(versionDir.resolve("lib-1.0-20261001.204500-53.jar"), "jar");
        var parent = new PomDependencies.Parent("com.acme", "parent", "2.0-SNAPSHOT");

        List<Path> files = ExtensionCache.snapshotFiles(List.of(
                new ResolvedArtifact("com.acme", "lib", "1.0-20261001.204500-53", jar)),
                Optional.of(parent));

        assertEquals(List.of(jar, versionDir.resolve("lib-1.0-20261001.204500-53.pom"),
                repo.resolve("com/acme/parent/2.0-SNAPSHOT/parent-2.0-SNAPSHOT.pom")), files);
    }

    @Test
    void artifactsNotLaidOutAsInARepositoryAreSkippedWhenLocatingIt() throws IOException {
        Path repo = dir.resolve("repository");
        Path flat = Files.writeString(Files.createDirectories(dir.resolve("flat")).resolve("x-1.0.jar"), "jar");
        Path wrongArtifactDir = artifact(repo, "com.acme", "other", "1.0");
        Path wrongGroup = artifact(repo, "org.elsewhere", "lib", "1.0");
        Path good = artifact(repo, "com.acme", "lib", "1.0");
        var parent = new PomDependencies.Parent("com.acme", "parent", "2.0-SNAPSHOT");

        List<Path> files = ExtensionCache.snapshotFiles(List.of(
                new ResolvedArtifact("com.acme", "x", "1.0", flat),
                new ResolvedArtifact("com.acme", "lib", "1.0", wrongArtifactDir),
                new ResolvedArtifact("com.acme", "lib", "1.0", wrongGroup),
                new ResolvedArtifact("com.acme", "lib", "1.0", good)), Optional.of(parent));

        assertEquals(List.of(repo.resolve("com/acme/parent/2.0-SNAPSHOT/parent-2.0-SNAPSHOT.pom")), files);
    }

    @Test
    void noRepositoryFoundMeansNoParentPom() throws IOException {
        Path flat = Files.writeString(Files.createDirectories(dir.resolve("flat")).resolve("x-1.0.jar"), "jar");

        assertTrue(ExtensionCache.snapshotFiles(List.of(new ResolvedArtifact("g", "x", "1.0", flat)),
                Optional.of(new PomDependencies.Parent("g", "parent", "1.0-SNAPSHOT"))).isEmpty());
    }

    @Test
    void releaseParentIsNotFingerprinted() throws IOException {
        Path jar = artifact(dir.resolve("repository"), "g", "a", "1.0");

        assertTrue(ExtensionCache.snapshotFiles(
                List.of(new ResolvedArtifact("g", "a", "1.0", jar)),
                Optional.of(new PomDependencies.Parent("g", "parent", "1.0"))).isEmpty());
    }

    @Test
    void eachProjectHasItsOwnCacheFile() {
        Path cacheDir = Path.of("/cache");

        assertNotEquals(ExtensionCache.fileFor(cacheDir, Path.of("/work/a")),
                ExtensionCache.fileFor(cacheDir, Path.of("/work/b")));
        assertEquals(cacheDir, ExtensionCache.fileFor(cacheDir, Path.of("/work/a")).getParent());
    }

    @Test
    void hashFollowsThePomContent() {
        assertEquals(ExtensionCache.hash("<project/>"), ExtensionCache.hash("<project/>"));
        assertNotEquals(ExtensionCache.hash("<project/>"), ExtensionCache.hash("<project> </project>"));
    }

    private static Path artifact(Path repo, String groupId, String artifactId, String version)
            throws IOException {
        Path versionDir = repo.resolve(groupId.replace('.', '/')).resolve(artifactId).resolve(version);
        Files.createDirectories(versionDir);
        Path jar = versionDir.resolve(artifactId + "-" + version + ".jar");
        Files.writeString(jar, "jar");
        return jar;
    }
}
