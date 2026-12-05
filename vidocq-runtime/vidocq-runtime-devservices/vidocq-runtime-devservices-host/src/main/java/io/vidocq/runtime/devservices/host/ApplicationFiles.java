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
package io.vidocq.runtime.devservices.host;

import io.vidocq.runtime.core.config.ExternalFileConfigSource;
import io.vidocq.runtime.core.config.PropertiesFileConfigSource;
import io.vidocq.runtime.spi.config.ConfigSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Reads the {@code vidocq.dev.*} tuning keys the application would itself read (spec §5): a lookup a
 * {@link DefaultDevServiceContext} can fall back to, after its seed, system properties and environment
 * variables, for a key starting with {@code vidocq.dev.}.
 */
public final class ApplicationFiles {

    /** The directory of this JVM, where an application in the same JVM resolves its relative paths. */
    private static final Path CURRENT_DIRECTORY = Path.of("");

    private ApplicationFiles() {}

    /**
     * The {@code vidocq.dev.*} keys of the application's files, as the application will read them: its external
     * file ({@code vidocq.config.file}, {@code vidocq.config.dir}, {@code VIDOCQ_CONFIG_DIR}, {@code ${java.home}/conf},
     * then {@code conf/}), over {@code vidocq.properties} and {@code application.properties} of {@code classesDir}. Other keys are
     * never answered (spec §5).
     */
    public static Function<String, Optional<String>> of(Path classesDir) {
        return of(classesDir, Map.of());
    }

    /**
     * {@link #of(Path)} for an application started with {@code systemProperties}, which win over the ones of this JVM
     * to name the external file.
     */
    public static Function<String, Optional<String>> of(Path classesDir, Map<String, String> systemProperties) {
        return of(classesDir, systemProperties, CURRENT_DIRECTORY);
    }

    /**
     * {@link #of(Path, Map)} for an application started in {@code workingDir}: its {@code conf/vidocq.properties}, and a
     * relative {@code vidocq.config.file} or {@code vidocq.config.dir}, are resolved from there (BUG-20261205-93).
     */
    public static Function<String, Optional<String>> of(Path classesDir, Map<String, String> systemProperties,
                                                        Path workingDir) {
        return read(classesDir, systemProperties, workingDir, key -> key.startsWith("vidocq.dev."));
    }

    /**
     * Every key of the same files, in the same order as {@link #of}, without its {@code vidocq.dev.} filter: what
     * {@link DefaultDevServiceContext#applicationProperty} answers, for a provider to learn what the application is
     * configured for (spec 2026-09-29-devservice-postgres-kind §3). Never a source of {@code property(key)}.
     */
    public static Function<String, Optional<String>> allOf(Path classesDir) {
        return allOf(classesDir, Map.of());
    }

    /** {@link #allOf(Path)} for an application started with {@code systemProperties}, as {@link #of(Path, Map)}. */
    public static Function<String, Optional<String>> allOf(Path classesDir, Map<String, String> systemProperties) {
        return allOf(classesDir, systemProperties, CURRENT_DIRECTORY);
    }

    /** {@link #allOf(Path, Map)} for an application started in {@code workingDir}, as {@link #of(Path, Map, Path)}. */
    public static Function<String, Optional<String>> allOf(Path classesDir, Map<String, String> systemProperties,
                                                           Path workingDir) {
        return read(classesDir, systemProperties, workingDir, key -> true);
    }

    /**
     * {@link #allOf(Path)}, reading {@code resourcesDir} instead when {@code classesDir} holds neither
     * {@code vidocq.properties} nor {@code application.properties} yet — a tree not built, where the dev host would
     * otherwise see no URL at all (#166). A file edited since the last build is still read as built.
     *
     * @param classesDir   the build's classes directory, such as {@code target/classes}
     * @param resourcesDir the source resources, such as {@code src/main/resources}
     */
    public static Function<String, Optional<String>> allOf(Path classesDir, Path resourcesDir) {
        return allOf(classesDir, resourcesDir, Map.of(), CURRENT_DIRECTORY);
    }

    /**
     * {@link #allOf(Path, Path)} for an application started with {@code systemProperties} in {@code workingDir}, as
     * {@link #of(Path, Map, Path)}.
     */
    public static Function<String, Optional<String>> allOf(Path classesDir, Path resourcesDir,
                                                           Map<String, String> systemProperties, Path workingDir) {
        boolean built = Files.isRegularFile(classesDir.resolve("vidocq.properties"))
                || Files.isRegularFile(classesDir.resolve("application.properties"));
        return allOf(built || resourcesDir == null ? classesDir : resourcesDir, systemProperties, workingDir);
    }

    private static Function<String, Optional<String>> read(Path classesDir, Map<String, String> systemProperties,
                                                          Path workingDir, Predicate<String> keys) {
        Map<String, String> values = new HashMap<>();
        // Lowest precedence first: a later source overwrites.
        copy(classpathSource(classesDir), keys, values);
        // The external file the application will read, searched from where it is started (BUG-20261205-93).
        copy(ExternalFileConfigSource.asApplicationReads(key -> Optional.ofNullable(systemProperties.get(key))
                .orElseGet(() -> System.getProperty(key)), workingDir), keys, values);
        Map<String, String> frozen = Map.copyOf(values);
        return key -> Optional.ofNullable(frozen.get(key));
    }

    /** {@code vidocq.properties} and {@code application.properties} of {@code classesDir} only, never the plugin's. */
    private static ConfigSource classpathSource(Path classesDir) {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try (URLClassLoader loader =
                new URLClassLoader(new URL[] {classesDir.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            thread.setContextClassLoader(loader);
            return new PropertiesFileConfigSource();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the application's files in " + classesDir, e);
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    private static void copy(ConfigSource source, Predicate<String> keys, Map<String, String> into) {
        for (String key : source.getPropertyNames()) {
            if (keys.test(key)) {
                String value = source.getValue(key);
                if (value != null) {
                    into.put(key, value);
                }
            }
        }
    }
}
