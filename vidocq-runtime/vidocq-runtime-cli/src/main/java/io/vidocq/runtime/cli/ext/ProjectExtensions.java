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

import io.vidocq.runtime.config.keys.KeyFiles;
import io.vidocq.runtime.tooling.DoctorFacts;
import io.vidocq.runtime.tooling.ExtensionCoordinate;
import io.vidocq.runtime.tooling.ExtensionJars;
import io.vidocq.runtime.tooling.KnownExtensions;
import io.vidocq.runtime.tooling.PomDependencies;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Finds the Vidocq extensions a project actually runs with — the ones it declares and
 * the ones they pull in transitively — by resolving its runtime classpath with Maven
 * and keeping every JAR that is an extension ({@link ExtensionJars#isExtension}).
 *
 * <p>The CLI's own {@code ServiceLoader} cannot answer this: the CLI ships no extension,
 * and the project's dependencies are not on its module path.</p>
 */
public final class ProjectExtensions {

    private static final String POM_XML = "pom.xml";

    /**
     * An extension present in the project's runtime classpath.
     *
     * @param id       the catalog short id when known, otherwise the artifactId
     * @param artifact the resolved dependency
     * @param direct   whether the project's {@code pom.xml} declares it itself
     */
    public record Installed(String id, ResolvedArtifact artifact, boolean direct) {}

    /** Outcome of {@link #resolve(Path, String)}: the extensions, or why Maven failed. */
    public sealed interface Resolution {
        /**
         * @param extensions the extensions on the runtime class path
         * @param described  the files of the resolved artifacts that describe configuration keys, in resolution
         *                   order: what {@code vidocq doctor} reads the descriptions from
         * @param runtimeCore whether {@code vidocq-runtime-core} is on the runtime class path
         * @param cached     served by {@link #fromCache} without running Maven
         */
        record Resolved(List<Installed> extensions, List<Path> described, boolean runtimeCore, boolean cached)
                implements Resolution {
            public Resolved {
                extensions = List.copyOf(extensions);
                described = List.copyOf(described);
            }
        }

        /**
         * @param reason      one-line cause
         * @param mavenOutput the tail of Maven's output, empty when Maven did not run
         */
        record Failed(String reason, String mavenOutput) implements Resolution {}
    }

    private ProjectExtensions() {}

    /**
     * What {@code cacheFile} recorded for the project in {@code projectDir}, when
     * {@link ExtensionCache#isValid} still holds — no Maven involved.
     */
    public static Optional<Resolution.Resolved> fromCache(Path projectDir, Path cacheFile) {
        try {
            if (!Files.isRegularFile(cacheFile)) {
                return Optional.empty();
            }
            String pomHash = ExtensionCache.hash(Files.readString(projectDir.resolve(POM_XML)));
            return ExtensionCache.read(Files.readString(cacheFile))
                    .filter(e -> ExtensionCache.isValid(e, pomHash, ExtensionCache::fingerprint))
                    .map(e -> new Resolution.Resolved(e.extensions(), e.described(), e.runtimeCore(), true));
        } catch (IOException _) {
            return Optional.empty();
        }
    }

    /**
     * {@link #resolve(Path, String)}, then records the answer in {@code cacheFile} for
     * {@link #fromCache}. A cache that cannot be written only costs the next run a resolution.
     */
    public static Resolution resolveAndCache(Path projectDir, String mavenExecutable, Path cacheFile) {
        List<ResolvedArtifact> resolved = new ArrayList<>();
        Resolution resolution = resolve(projectDir, mavenExecutable, resolved);
        if (resolution instanceof Resolution.Resolved r) {
            try {
                String pomXml = Files.readString(projectDir.resolve(POM_XML));
                List<ExtensionCache.Fingerprint> snapshots = new ArrayList<>();
                for (Path file : ExtensionCache.snapshotFiles(resolved, PomDependencies.parent(pomXml))) {
                    ExtensionCache.Fingerprint fp = ExtensionCache.fingerprint(file);
                    if (fp == null) {
                        return resolution; // cannot vouch for it later: do not cache
                    }
                    snapshots.add(fp);
                }
                Files.createDirectories(cacheFile.getParent());
                Files.writeString(cacheFile, ExtensionCache.write(new ExtensionCache.Entry(
                        ExtensionCache.hash(pomXml), snapshots, r.extensions(), r.described(), r.runtimeCore())));
            } catch (IOException | IllegalArgumentException _) {
                // best effort: the next run resolves again
            }
        }
        return resolution;
    }

    /**
     * Resolves the project in {@code projectDir} with Maven (slow: Maven boots and may
     * download artifacts) and returns the extensions on its runtime classpath.
     */
    public static Resolution resolve(Path projectDir, String mavenExecutable) {
        return resolve(projectDir, mavenExecutable, new ArrayList<>());
    }

    private static Resolution resolve(Path projectDir, String mavenExecutable,
                                      List<ResolvedArtifact> resolvedOut) {
        Path pom = projectDir.resolve(POM_XML);
        Path output = null;
        Path log = null;
        try {
            output = TempFiles.createFile("vidocq-deps", ".txt");
            log = TempFiles.createFile("vidocq-deps", ".log");
            Process process = new ProcessBuilder(DependencyList.command(mavenExecutable, output))
                    .directory(projectDir.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            int exit = process.waitFor();
            if (exit != 0) {
                return new Resolution.Failed("Maven exited with code " + exit, lastLines(log));
            }
            List<ResolvedArtifact> resolved = DependencyList.parse(Files.readString(output));
            List<ExtensionCoordinate> declared = PomDependencies.parse(Files.readString(pom));
            resolvedOut.addAll(resolved);
            return new Resolution.Resolved(detect(resolved, declared), described(resolved),
                    resolved.stream().anyMatch(a -> DoctorFacts.RUNTIME_CORE.equals(a.coordinate())), false);
        } catch (IOException | IllegalArgumentException e) {
            return new Resolution.Failed(String.valueOf(e.getMessage()), "");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return new Resolution.Failed("interrupted", "");
        } finally {
            deleteQuietly(output);
            deleteQuietly(log);
        }
    }

    /**
     * Keeps the {@code resolved} artifacts whose JAR is an extension ({@link ExtensionJars#isExtension}: its
     * descriptor, or the extension SPI), in resolution order. Pure apart from reading the JARs.
     */
    public static List<Installed> detect(List<ResolvedArtifact> resolved,
                                         List<ExtensionCoordinate> declared) {
        List<Installed> result = new ArrayList<>();
        for (ResolvedArtifact artifact : resolved) {
            if (ExtensionJars.isExtension(artifact.file())) {
                result.add(new Installed(KnownExtensions.idOf(artifact.coordinate()), artifact,
                        declared.contains(artifact.coordinate())));
            }
        }
        return result;
    }

    /**
     * The files of {@code resolved} that describe configuration keys, in resolution order: a jar that ships
     * {@code META-INF/vidocq/config-user-keys.properties} or {@code config-keys.properties}.
     */
    public static List<Path> described(List<ResolvedArtifact> resolved) {
        return resolved.stream().map(ResolvedArtifact::file).filter(KeyFiles::present).toList();
    }

    private static String lastLines(Path log) {
        try {
            List<String> lines = Files.readAllLines(log);
            List<String> tail = lines.subList(Math.max(0, lines.size() - 15), lines.size());
            return String.join("\n", tail);
        } catch (IOException _) {
            return "";
        }
    }

    private static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException _) {
            // best effort
        }
    }
}
