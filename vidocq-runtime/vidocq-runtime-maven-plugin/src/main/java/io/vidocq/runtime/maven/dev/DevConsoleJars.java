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

import io.vidocq.runtime.maven.depgen.AetherArtifactResolver;
import org.apache.maven.artifact.Artifact;
import org.eclipse.aether.repository.RemoteRepository;

import java.lang.module.FindException;
import java.lang.module.ModuleFinder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The dev console for {@code vidocq:dev} (Vidocq/vidocq#143), from this plugin's own dependencies, as
 * {@link DevServicesExtensionJar} does for the dev services: the console, its SPI and the reader of the key
 * descriptions its {@code config} panel types the keys with, each unless the project already has it. The console
 * serves its page over Chappe: without the project's HTTP server extension, nothing is added, so that a CLI
 * application never starts a listener because it runs under {@code vidocq:dev}.
 */
final class DevConsoleJars {

    static final String CHAPPE_KEY =
            "io.vidocq.runtime.extensions.essentials:vidocq-runtime-chappe-webserver-extension";
    static final String CONSOLE_KEY = "io.vidocq.runtime.extensions.essentials:vidocq-runtime-devconsole-extension";
    static final String SPI_KEY = "io.vidocq.runtime:vidocq-runtime-devconsole-spi";
    /**
     * The reader of the key descriptions, which the console requires since its {@code config} panel types the keys
     * (Vidocq/vidocq#1000). Only for a console that {@linkplain #requiresKeyReader requires} it: an older console
     * does not, and a runtime before 0.4.0 has none.
     */
    static final String CONFIG_KEYS_KEY = "io.vidocq.runtime:vidocq-runtime-config-keys";

    /** What the console needs on the child's module path, in that order. */
    private static final List<String> KEYS = List.of(CONSOLE_KEY, SPI_KEY, CONFIG_KEYS_KEY);

    private DevConsoleJars() {}

    /**
     * The version the dev console and its SPI are resolved at: the application's Vidocq runtime, read from its
     * Chappe extension (the console needs it, so it is there), as a base version ({@code 0.3.0-SNAPSHOT} for a
     * timestamped snapshot); {@code fallback}, the plugin's own version, without it (#148).
     */
    static String runtimeVersion(Collection<Artifact> projectArtifacts, String fallback) {
        for (Artifact artifact : projectArtifacts) {
            if (CHAPPE_KEY.equals(artifact.getGroupId() + ":" + artifact.getArtifactId())) {
                return artifact.getBaseVersion();
            }
        }
        return fallback;
    }

    /** The warning when the application's runtime is not this plugin's version, or {@code null} when it is. */
    static String versionWarning(String runtimeVersion, String pluginVersion) {
        if (runtimeVersion.equals(pluginVersion)) {
            return null;
        }
        return "Dev tools: the application runs Vidocq " + runtimeVersion + " and vidocq-runtime-maven-plugin is "
                + pluginVersion + "; the dev console follows the application (" + runtimeVersion
                + "). Align both versions if the console misbehaves.";
    }

    /**
     * Where the console is looked for: the project's repositories, then the plugin repositories — a snapshot
     * repository may be declared only as a plugin repository — each repository (by id) once (#148).
     */
    static List<RemoteRepository> repositories(List<RemoteRepository> project, List<RemoteRepository> plugin) {
        return AetherArtifactResolver.repositories(project, plugin);
    }

    /** Whether {@code projectArtifacts} already has the Chappe HTTP server extension (Vidocq/vidocq#143). */
    static boolean needsConsole(Collection<Artifact> projectArtifacts) {
        for (Artifact artifact : projectArtifacts) {
            if (CHAPPE_KEY.equals(artifact.getGroupId() + ":" + artifact.getArtifactId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The console keys that are neither among {@code projectArtifacts} nor in {@code alreadyOnPath}: the only ones to
     * resolve, so that a project that declares the console never needs a repository for it.
     */
    static List<String> missingKeys(Collection<Artifact> projectArtifacts, Set<String> alreadyOnPath) {
        Set<String> onPath = new HashSet<>(alreadyOnPath);
        for (Artifact artifact : projectArtifacts) {
            onPath.add(artifact.getGroupId() + ":" + artifact.getArtifactId());
        }
        List<String> missing = new ArrayList<>();
        for (String key : KEYS) {
            if (!onPath.contains(key)) {
                missing.add(key);
            }
        }
        return missing;
    }

    /** The module of the key reader, which the console's descriptor requires since Vidocq/vidocq#1000. */
    static final String CONFIG_KEYS_MODULE = "io.vidocq.runtime.config.keys";

    /**
     * Whether the console in {@code consoleJar} requires the key reader, as its module descriptor says. A jar that
     * cannot be read is taken as requiring it: the console then comes with its key reader or not at all.
     */
    static boolean requiresKeyReader(Path consoleJar) {
        if (!Files.isRegularFile(consoleJar)) {
            return true;
        }
        try {
            return ModuleFinder.of(consoleJar).findAll().stream()
                    .flatMap(module -> module.descriptor().requires().stream())
                    .anyMatch(requires -> requires.name().equals(CONFIG_KEYS_MODULE));
        } catch (FindException _) {
            return true;
        }
    }

    /**
     * What {@code vidocq:dev} adds of the console: the {@link #missingKeys missing} jars, each from
     * {@code resolver}, added by {@link #resolve}. The key reader is looked up only for a console that requires it,
     * and the console comes whole or not at all: without its SPI or its key reader, the child's module graph would
     * not resolve and the application would not start, so it is left out and the application starts without it.
     */
    static List<Path> resolveMissing(Collection<Artifact> projectArtifacts, Set<String> addedKeys,
            Function<String, Artifact> resolver, Consumer<String> info) {
        Map<String, Artifact> found = new LinkedHashMap<>();
        for (String key : missingKeys(projectArtifacts, addedKeys)) {
            if (CONFIG_KEYS_KEY.equals(key) && !keyReaderNeeded(found, projectArtifacts)) {
                continue;
            }
            Artifact artifact = resolver.apply(key);
            if (artifact == null) {
                return List.of();
            }
            found.put(key, artifact);
        }
        return resolve(found, projectArtifacts, info, addedKeys);
    }

    /** Whether the console about to be added, or the project's own, requires the key reader. */
    private static boolean keyReaderNeeded(Map<String, Artifact> found, Collection<Artifact> projectArtifacts) {
        Artifact console = found.get(CONSOLE_KEY);
        if (console == null) {
            console = projectArtifacts.stream()
                    .filter(artifact -> CONSOLE_KEY.equals(artifact.getGroupId() + ":" + artifact.getArtifactId()))
                    .findFirst().orElse(null);
        }
        return console == null || console.getFile() == null || requiresKeyReader(console.getFile().toPath());
    }

    /** As {@link #resolve(Map, Collection, Consumer, Set)}, discarding which keys were actually added. */
    static List<Path> resolve(Map<String, Artifact> pluginArtifacts, Collection<Artifact> projectArtifacts,
            Consumer<String> info) {
        return resolve(pluginArtifacts, projectArtifacts, info, new HashSet<>());
    }

    /**
     * The console, its SPI and the key reader, unless the project already has one or lacks Chappe; the key reader
     * is left out when {@code pluginArtifacts} lacks it and the console does not {@linkplain #requiresKeyReader
     * require} it. {@code addedKeys} holds, on entry, the keys an earlier step already put on the path (the dev
     * services bring the SPI too), which are not added again; it collects the {@code groupId:artifactId} of every jar actually added, so the caller can seed
     * {@link DevCompanions#collect} with them: a companion whose own transitive dependencies include the SPI must not
     * add it a second time (Vidocq/vidocq#143, spec §5.3 "never twice").
     */
    static List<Path> resolve(Map<String, Artifact> pluginArtifacts, Collection<Artifact> projectArtifacts,
            Consumer<String> info, Set<String> addedKeys) {
        Set<String> onPath = new HashSet<>(addedKeys);
        for (Artifact artifact : projectArtifacts) {
            onPath.add(artifact.getGroupId() + ":" + artifact.getArtifactId());
        }
        if (!onPath.contains(CHAPPE_KEY)) {
            info.accept("Dev tools: no dev console, it needs vidocq-runtime-chappe-webserver-extension");
            return List.of();
        }
        List<Path> jars = new ArrayList<>();
        for (String key : KEYS) {
            Path jar = onPath.contains(key) ? null : jarToAdd(key, pluginArtifacts, projectArtifacts);
            if (jar != null) {
                jars.add(jar);
                addedKeys.add(key);
            }
        }
        return jars;
    }

    /**
     * The jar of {@code key} among {@code pluginArtifacts}; {@code null} for a key reader it lacks that the console
     * does not require.
     *
     * @throws IllegalStateException when it lacks another: a broken plugin installation
     */
    private static Path jarToAdd(String key, Map<String, Artifact> pluginArtifacts,
            Collection<Artifact> projectArtifacts) {
        Artifact artifact = pluginArtifacts == null ? null : pluginArtifacts.get(key);
        if (artifact != null && artifact.getFile() != null) {
            return artifact.getFile().toPath();
        }
        if (CONFIG_KEYS_KEY.equals(key)
                && !keyReaderNeeded(pluginArtifacts == null ? Map.of() : pluginArtifacts, projectArtifacts)) {
            return null;
        }
        throw new IllegalStateException("The vidocq plugin lacks " + key + ": a broken plugin installation");
    }
}
