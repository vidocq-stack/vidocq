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
package io.vidocq.runtime.maven.dev;

import io.vidocq.runtime.maven.DevOnlyJars;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.eclipse.aether.graph.DefaultDependencyNode;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.DependencyNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DevCompanions#companionOf} reads a jar's {@code META-INF/vidocq/dev-companion} descriptor, and {@link
 * DevCompanions#collect} resolves and adds each project artifact's companion, skipping what is already on the path and
 * never bringing in runtime code the application lacks (Vidocq/vidocq#143).
 */
class DevCompanionsTest {

    @Test
    void theDescriptorNamesOneCompanion(@TempDir Path dir) throws Exception {
        Path a = withDescriptor(dir, "a.jar", "# comment\n\nvidocq-runtime-knock-health-extension-dev\n");
        assertEquals(Optional.of("vidocq-runtime-knock-health-extension-dev"), DevCompanions.companionOf(a, w -> {}));
        assertEquals(Optional.empty(), DevCompanions.companionOf(plainJar(dir, "b.jar"), w -> {}));
        List<String> warnings = new ArrayList<>();
        Path c = withDescriptor(dir, "c.jar", "one\ntwo\n");
        assertEquals(Optional.empty(), DevCompanions.companionOf(c, warnings::add));
        Path d = withDescriptor(dir, "d.jar", "bad id!");
        assertEquals(Optional.empty(), DevCompanions.companionOf(d, warnings::add));
        assertEquals(2, warnings.size(), warnings.toString());
    }

    @Test
    void aCompanionAndItsDevOnlyDependenciesAreAddedOnce(@TempDir Path dir) throws Exception {
        String group = "io.vidocq.runtime.extensions.microprofile";
        String knockAid = "vidocq-runtime-knock-health-extension";
        Artifact knock = artifact(group, knockAid, withDescriptor(dir, "knock.jar", knockAid + "-dev"));
        Path dev = markedJar(dir, "knock-dev.jar");
        Path spi = markedJar(dir, "spi.jar");
        DevCompanions.Resolver resolver = coords -> List.of(
                new DevCompanions.Resolved(group + ":" + knockAid + "-dev", dev),
                new DevCompanions.Resolved(group + ":" + knockAid, knock.getFile().toPath()),
                new DevCompanions.Resolved("io.vidocq.runtime:vidocq-runtime-devconsole-spi", spi));

        List<Path> added = DevCompanions.collect(List.of(knock), resolver, w -> {}, i -> {});

        assertEquals(List.of(dev, spi), added, "the extension itself is already on the path");
    }

    @Test
    void aCompanionNeedingRuntimeCodeTheApplicationLacksIsSkipped(@TempDir Path dir) throws Exception {
        Artifact knock = artifact("g", "ext", withDescriptor(dir, "ext.jar", "ext-dev"));
        Path dev = markedJar(dir, "ext-dev.jar");
        Path runtimeLib = plainJar(dir, "lib.jar");
        List<String> warnings = new ArrayList<>();

        List<Path> added = DevCompanions.collect(List.of(knock), coords -> List.of(
                new DevCompanions.Resolved("g:ext-dev", dev), new DevCompanions.Resolved("g:lib", runtimeLib)),
                warnings::add, i -> {});

        assertEquals(List.of(), added);
        assertTrue(warnings.getFirst().contains("g:lib"), warnings.toString());
    }

    @Test
    void anUnresolvableCompanionWarnsAndNeverFails(@TempDir Path dir) throws Exception {
        Artifact knock = artifact("g", "ext", withDescriptor(dir, "ext.jar", "ext-dev"));
        List<String> warnings = new ArrayList<>();

        List<Path> added = DevCompanions.collect(List.of(knock), coords -> {
            throw new IllegalStateException("offline");
        }, warnings::add, i -> {});

        assertEquals(List.of(), added);
        assertTrue(warnings.getFirst().contains("g:ext-dev:1.0"), warnings.toString());
    }

    /**
     * The console step already put the SPI on the module path (Vidocq/vidocq#143, spec §5.3 "never twice"): even
     * though the companion's own transitive dependencies include it, it must not be added a second time.
     */
    @Test
    void aJarTheConsoleStepAlreadyAddedIsNotAddedAgainByCompanions(@TempDir Path dir) throws Exception {
        Artifact knock = artifact("g", "ext", withDescriptor(dir, "ext.jar", "ext-dev"));
        Path dev = markedJar(dir, "ext-dev.jar");
        Path spi = markedJar(dir, "spi.jar");
        Set<String> alreadyOnPath = new HashSet<>(Set.of("io.vidocq.runtime:vidocq-runtime-devconsole-spi"));

        List<Path> added = DevCompanions.collect(List.of(knock), coords -> List.of(
                new DevCompanions.Resolved("g:ext-dev", dev),
                new DevCompanions.Resolved("io.vidocq.runtime:vidocq-runtime-devconsole-spi", spi)),
                w -> {}, i -> {}, alreadyOnPath);

        assertEquals(List.of(dev), added, "the SPI jar the console step already added must not be added twice");
    }

    /**
     * The console SPI is an ordinary API jar, not marked dev-only, yet a companion that implements a live panel always
     * needs it; the console step adds it anyway, so it is the one unmarked dependency a companion may bring.
     */
    @Test
    void theConsoleSpiIsAnAllowedCompanionDependency(@TempDir Path dir) throws Exception {
        Artifact knock = artifact("g", "ext", withDescriptor(dir, "ext.jar", "ext-dev"));
        Path dev = markedJar(dir, "ext-dev.jar");
        Path spi = plainJar(dir, "spi.jar");
        List<String> warnings = new ArrayList<>();

        List<Path> added = DevCompanions.collect(List.of(knock), coords -> List.of(
                new DevCompanions.Resolved("g:ext-dev", dev),
                new DevCompanions.Resolved(DevConsoleJars.SPI_KEY, spi)),
                warnings::add, i -> {});

        assertEquals(List.of(dev, spi), added);
        assertEquals(List.of(), warnings);
    }

    /** A remote snapshot resolves at its timestamped version; its companion has its own build number. */
    @Test
    void aSnapshotCompanionIsResolvedAtTheBaseVersion(@TempDir Path dir) throws Exception {
        Artifact knock = new DefaultArtifact("g", "ext", "0.4.0-20260926.101010-3", "runtime", "jar", null,
                new DefaultArtifactHandler("jar"));
        knock.setFile(withDescriptor(dir, "ext.jar", "ext-dev").toFile());
        Path dev = markedJar(dir, "ext-dev.jar");
        List<String> asked = new ArrayList<>();

        DevCompanions.collect(List.of(knock), coords -> {
            asked.add(coords);
            return List.of(new DevCompanions.Resolved("g:ext-dev", dev));
        }, w -> {}, i -> {});

        assertEquals(List.of("g:ext-dev:0.4.0-SNAPSHOT"), asked);
    }

    /**
     * BUG-20261106-04: {@code vidocq-runtime-mansart-data-extension-dev} declares the JTA API optional and requires it
     * {@code static} (without it, a write commits). Resolved as the root of a request, the companion kept that direct
     * optional dependency, which the application lacked, so the Mansart Data panel was dropped. Only what the companion
     * needs is resolved: an optional dependency is left out, and so is everything under it.
     */
    @Test
    void aCompanionsOptionalDependenciesAreNotResolved() {
        DependencyNode companion = node("io.vidocq.runtime.extensions.jakartaee.web:"
                + "vidocq-runtime-mansart-data-extension-dev:0.4.0-RC2", false);
        DependencyNode spi = node(DevConsoleJars.SPI_KEY + ":0.4.0-RC2", false);
        DependencyNode jta = node("jakarta.transaction:jakarta.transaction-api:2.0.1", true);
        DependencyNode underJta = node("g:needed-by-jta:1.0", false);

        assertTrue(DevCompanions.WITHOUT_OPTIONAL.accept(companion, List.of()), "the companion itself");
        assertTrue(DevCompanions.WITHOUT_OPTIONAL.accept(spi, List.of(companion)), "a dependency it needs");
        assertFalse(DevCompanions.WITHOUT_OPTIONAL.accept(jta, List.of(companion)), "an optional dependency");
        assertFalse(DevCompanions.WITHOUT_OPTIONAL.accept(underJta, List.of(jta, companion)),
                "a dependency of an optional one");
    }

    private static DependencyNode node(String coordinates, boolean optional) {
        return new DefaultDependencyNode(new Dependency(
                new org.eclipse.aether.artifact.DefaultArtifact(coordinates), "runtime", optional));
    }

    /**
     * An extension built before #764 names its companion in {@code META-INF/vidocq/dev-module}: it keeps its live
     * panel.
     */
    @Test
    void theFormerDescriptorNameIsStillRead(@TempDir Path dir) throws Exception {
        Path jar = withDescriptors(dir, "old.jar", Map.of("META-INF/vidocq/dev-module", "ext-dev\n"));

        assertEquals(Optional.of("ext-dev"), DevCompanions.companionOf(jar, w -> {}));
    }

    @Test
    void theDescriptorIsDevCompanion(@TempDir Path dir) throws Exception {
        Path jar = withDescriptors(dir, "new.jar", Map.of("META-INF/vidocq/dev-companion", "ext-dev\n"));

        assertEquals("META-INF/vidocq/dev-companion", DevCompanions.DESCRIPTOR);
        assertEquals(Optional.of("ext-dev"), DevCompanions.companionOf(jar, w -> {}));
    }

    /** A jar that carries both names, during the transition: the new one wins, and the companion is added once. */
    @Test
    void aJarWithBothDescriptorsGetsOneCompanion(@TempDir Path dir) throws Exception {
        Map<String, String> both = new LinkedHashMap<>();
        both.put("META-INF/vidocq/dev-module", "old-dev\n");
        both.put("META-INF/vidocq/dev-companion", "ext-dev\n");
        Artifact ext = artifact("g", "ext", withDescriptors(dir, "both.jar", both));
        Path dev = markedJar(dir, "ext-dev.jar");
        List<String> asked = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        List<Path> added = DevCompanions.collect(List.of(ext), coords -> {
            asked.add(coords);
            return List.of(new DevCompanions.Resolved("g:ext-dev", dev));
        }, warnings::add, i -> {});

        assertEquals(List.of("g:ext-dev:1.0"), asked);
        assertEquals(List.of(dev), added);
        assertEquals(List.of(), warnings);
    }

    /** A jar carrying the {@value DevCompanions#DESCRIPTOR} descriptor, no manifest attribute of its own. */
    static Path withDescriptor(Path dir, String name, String content) throws Exception {
        return withDescriptors(dir, name, Map.of(DevCompanions.DESCRIPTOR, content));
    }

    /** A jar carrying each entry of {@code entries} (name to content), in their order. */
    static Path withDescriptors(Path dir, String name, Map<String, String> entries) throws Exception {
        Path jar = dir.resolve(name);
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        try (OutputStream out = Files.newOutputStream(jar);
                JarOutputStream jarOut = new JarOutputStream(out, manifest)) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                jarOut.putNextEntry(new ZipEntry(entry.getKey()));
                jarOut.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                jarOut.closeEntry();
            }
        }
        return jar;
    }

    /** A jar with the {@code Vidocq-Dev-Only: true} manifest entry — a dev-only runtime dependency. */
    static Path markedJar(Path dir, String name) throws Exception {
        Path jar = dir.resolve(name);
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue(DevOnlyJars.MANIFEST_ENTRY, "true");
        try (OutputStream out = Files.newOutputStream(jar);
                JarOutputStream jarOut = new JarOutputStream(out, manifest)) {
            jarOut.putNextEntry(new ZipEntry("a/A.class"));
            jarOut.closeEntry();
        }
        return jar;
    }

    /** A plain jar: no descriptor, no dev-only manifest entry — ordinary runtime code. */
    static Path plainJar(Path dir, String name) throws Exception {
        Path jar = dir.resolve(name);
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        try (OutputStream out = Files.newOutputStream(jar);
                JarOutputStream jarOut = new JarOutputStream(out, manifest)) {
            jarOut.putNextEntry(new ZipEntry("a/A.class"));
            jarOut.closeEntry();
        }
        return jar;
    }

    static Artifact artifact(String groupId, String artifactId, Path jar) {
        Artifact artifact = new DefaultArtifact(groupId, artifactId, "1.0", "runtime", "jar", null,
                new DefaultArtifactHandler("jar"));
        artifact.setFile(jar.toFile());
        return artifact;
    }
}
