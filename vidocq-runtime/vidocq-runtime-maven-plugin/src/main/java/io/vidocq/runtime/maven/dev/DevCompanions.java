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

import io.vidocq.runtime.core.LayerSplit;
import io.vidocq.runtime.maven.DevOnlyJars;
import org.apache.maven.artifact.Artifact;
import org.eclipse.aether.graph.DependencyFilter;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.resolution.DependencyResolutionException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;

/**
 * The {@code -dev} companions of the project's extensions (Vidocq/vidocq#143): each runtime extension with a live
 * panel names its companion in {@value #DESCRIPTOR}, same groupId and version. {@code vidocq:dev} adds each companion
 * with its dev-only runtime dependencies, never a jar already on the path, and never a companion that would bring
 * runtime code the application does not have. The console SPI is the one exception: an ordinary API jar, not marked
 * dev-only, that every companion needs and that comes with the console anyway. A companion that cannot be resolved
 * costs its live panel only.
 */
final class DevCompanions {

    static final String DESCRIPTOR = "META-INF/vidocq/dev-companion";
    /**
     * The name of {@link #DESCRIPTOR} up to 0.5.x (#764), read only when a jar has no {@link #DESCRIPTOR}: an extension
     * built before the rename keeps its live panel. 1.0.0 ships it, and the 1.x promise keeps what 1.0.0 accepts, so
     * this fallback stays through 1.x and can go at 2.0, not at the next minor release.
     */
    static final String FORMER_DESCRIPTOR = "META-INF/vidocq/dev-module";
    static final Pattern ARTIFACT_ID = Pattern.compile("\\w[\\w.-]*");
    /** The prefix of every line this class logs. */
    private static final String DEV_TOOLS = "Dev tools: ";

    /**
     * Keeps out of a companion's resolution its optional dependencies, and what they bring. Resolved as the root of a
     * request, a companion keeps its direct optional dependencies, which Maven drops only further down. A companion
     * that declares one optional runs without it — {@code vidocq-runtime-mansart-data-extension-dev} requires the JTA
     * API {@code static} and commits a write when it is missing — so it must not count as runtime code the application
     * lacks (BUG-20261106-04). When the application has it, it is on the module path already.
     */
    static final DependencyFilter WITHOUT_OPTIONAL =
            (node, parents) -> required(node) && parents.stream().allMatch(DevCompanions::required);

    private static boolean required(DependencyNode node) {
        return node.getDependency() == null || !node.getDependency().isOptional();
    }

    /** One resolved jar: {@code groupId:artifactId} and its file. */
    record Resolved(String key, Path file) {}

    /** Resolves {@code groupId:artifactId:version} and its runtime dependencies. */
    @FunctionalInterface
    interface Resolver {
        List<Resolved> resolve(String coordinates) throws DependencyResolutionException;
    }

    private DevCompanions() {}

    /**
     * The companion artifactId {@code jar} names, if it has a readable descriptor: {@link #DESCRIPTOR}, or else {@link
     * #FORMER_DESCRIPTOR}. A jar with both is read once, from the first.
     */
    static Optional<String> companionOf(Path jar, Consumer<String> warn) {
        if (jar == null || !Files.isRegularFile(jar)) {
            return Optional.empty();
        }
        try (JarFile file = new JarFile(jar.toFile())) {
            ZipEntry entry = file.getEntry(DESCRIPTOR);
            if (entry == null) {
                entry = file.getEntry(FORMER_DESCRIPTOR);
            }
            if (entry == null) {
                return Optional.empty();
            }
            List<String> ids = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(file.getInputStream(entry), StandardCharsets.UTF_8))) {
                for (String line; (line = reader.readLine()) != null; ) {
                    String id = line.strip();
                    if (!id.isEmpty() && !id.startsWith("#")) {
                        ids.add(id);
                    }
                }
            }
            if (ids.size() != 1 || !ARTIFACT_ID.matcher(ids.getFirst()).matches()) {
                warn.accept(DEV_TOOLS + entry.getName() + " of " + jar.getFileName()
                        + " must hold one artifactId; that extension gets no dev companion");
                return Optional.empty();
            }
            return Optional.of(ids.getFirst());
        } catch (IOException | SecurityException _) {
            warn.accept(DEV_TOOLS + jar.getFileName() + " cannot be read; that extension gets no dev companion");
            return Optional.empty();
        }
    }

    /** As {@link #collect(Collection, Resolver, Consumer, Consumer, Set)}, with nothing already on the path. */
    static List<Path> collect(Collection<Artifact> projectArtifacts, Resolver resolver, Consumer<String> warn,
            Consumer<String> info) {
        return collect(projectArtifacts, resolver, warn, info, Set.of());
    }

    /**
     * The jars to add to the child's module path, in the order of the project's artifacts. {@code alreadyOnPath} —
     * the keys ({@code groupId:artifactId}) of jars an earlier step already added, e.g. the dev console and its SPI
     * ({@link DevConsoleJars#resolve(java.util.Map, Collection, Consumer, Set)}) — is read only: a companion's own
     * transitive dependencies must not add any of them again (Vidocq/vidocq#143, spec §5.3 "never twice").
     */
    static List<Path> collect(Collection<Artifact> projectArtifacts, Resolver resolver, Consumer<String> warn,
            Consumer<String> info, Set<String> alreadyOnPath) {
        Set<String> onPath = new HashSet<>(alreadyOnPath);
        for (Artifact artifact : projectArtifacts) {
            onPath.add(artifact.getGroupId() + ":" + artifact.getArtifactId());
        }
        List<Path> added = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (Artifact artifact : projectArtifacts) {
            addCompanion(artifact, resolver, warn, onPath, added).ifPresent(names::add);
        }
        if (!names.isEmpty()) {
            info.accept(DEV_TOOLS + String.join(", ", names));
        }
        return added;
    }

    /**
     * Adds to {@code added} the jars of the companion of {@code artifact} that are not {@code onPath} yet.
     *
     * @return the companion's artifactId, or empty when it has none or it cannot be added
     */
    private static Optional<String> addCompanion(Artifact artifact, Resolver resolver, Consumer<String> warn,
            Set<String> onPath, List<Path> added) {
        if (artifact.getFile() == null) {
            return Optional.empty();
        }
        Optional<String> companion = companionOf(artifact.getFile().toPath(), warn);
        if (companion.isEmpty()) {
            return companion;
        }
        String key = artifact.getGroupId() + ":" + companion.get();
        if (onPath.contains(key)) {
            return Optional.empty();
        }
        // The base version: a remote snapshot resolves at its timestamp, and the companion has a build number
        // of its own.
        String coordinates = key + ":" + artifact.getBaseVersion();
        List<Resolved> resolved;
        try {
            resolved = resolver.resolve(coordinates);
        } catch (Exception unresolvable) {
            warn.accept(DEV_TOOLS + coordinates + " not found (" + unresolvable.getClass().getSimpleName()
                    + "); the " + artifact.getArtifactId() + " panel shows its boot facts only. Run the build"
                    + " once online, or mvn -U");
            return Optional.empty();
        }
        List<Resolved> toAdd = new ArrayList<>();
        String foreign = foreignJar(resolved, onPath, toAdd);
        if (foreign != null) {
            warn.accept(DEV_TOOLS + coordinates + " needs " + foreign
                    + ", which the application does not have; its panel shows its boot facts only");
            return Optional.empty();
        }
        for (Resolved jar : toAdd) {
            onPath.add(jar.key());
            added.add(jar.file());
        }
        return companion;
    }

    /**
     * Collects in {@code toAdd} the resolved jars not {@code onPath} yet, up to the first one that is neither the SPI
     * nor dev-only.
     *
     * @return the key of that foreign jar, or {@code null} when there is none
     */
    private static String foreignJar(List<Resolved> resolved, Set<String> onPath, List<Resolved> toAdd) {
        for (Resolved jar : resolved) {
            if (!onPath.contains(jar.key())) {
                if (!DevConsoleJars.SPI_KEY.equals(jar.key()) && !DevOnlyJars.isDevOnly(jar.file())) {
                    return jar.key();
                }
                toAdd.add(jar);
            }
        }
        return null;
    }

    /**
     * Whether the manifest of {@code jar} says {@value LayerSplit#APPLICATION_LAYER_ATTRIBUTE}{@code : true}: a dev
     * tool that rides in the application layer ({@link VidocqDevMojo#addDevTools}).
     */
    static boolean ridesInTheApplicationLayer(Path jar) {
        try (var file = new JarFile(jar.toFile())) {
            Manifest manifest = file.getManifest();
            return manifest != null && Boolean.parseBoolean(
                    manifest.getMainAttributes().getValue(LayerSplit.APPLICATION_LAYER_ATTRIBUTE));
        } catch (IOException _) {
            // Unreadable here, unreadable for the child too: it stays where the dev tools always went.
            return false;
        }
    }
}
