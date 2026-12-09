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
package io.vidocq.runtime.core.config;

import io.vidocq.runtime.spi.config.ConfigSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Source that reads a file {@code vidocq.properties} <b>external</b> to the jar
 * application — typically {@code dist/conf/vidocq.properties} of an image
 * jlink/jpackage. Allows an operator to override the config without
 * recompiled.
 *
 * <h3>File search (first found wins)</h3>
 * <ol>
 *   <li>{@code -Dvidocq.config.file=&lt;file&gt;} — the file itself, of any name: {@code vidocq run --config}. It must
 *       exist ({@link #requireNamedFile}); the directories below are then not searched.</li>
 *   <li>{@code -Dvidocq.config.dir=&lt;path&gt;} — explicit system property.</li>
 *   <li>{@code VIDOCQ_CONFIG_DIR=&lt;path&gt;} — environment variable (Docker / k8s).</li>
 *   <li>{@code ${java.home}/conf} — jlink standalone convention (the image runtime
 *       embeds {@code conf/} sibling of {@code bin/}).</li>
 *   <li>{@code ./conf} — working dir convention (manual launch).</li>
 * </ol>
 *
 * <p>Ordinal 250 — wins against {@link PropertiesFileConfigSource} (classpath, 100)
 * but remains dominated by environment variables (300) and properties
 * system (400), in accordance with the MicroProfile Config convention.</p>
 *
 * <p>If no file is found, the source is empty (effective ordinal without
 * effect).</p>
 */
public final class ExternalFileConfigSource implements ConfigSource {

    private static final System.Logger LOG =
            System.getLogger(ExternalFileConfigSource.class.getName());

    private static final String FILE_NAME = "vidocq.properties";
    private static final String FILE_PROPERTY = "vidocq.config.file";
    private static final String DIR_PROPERTY = "vidocq.config.dir";
    private static final String DIR_VARIABLE = "VIDOCQ_CONFIG_DIR";

    /** The directory of this JVM: {@code Path.of("").resolve(p)} is {@code p}, as the application reads it. */
    private static final Path CURRENT_DIRECTORY = Path.of("");

    private final Path resolvedFile;
    private final Properties properties;

    public ExternalFileConfigSource() {
        this(locate(System::getProperty, CURRENT_DIRECTORY));
    }

    private ExternalFileConfigSource(Path file) {
        this.resolvedFile = file;
        this.properties = load(file);
    }

    /**
     * The source of an application started with the system properties {@code system} gives, when one of them or
     * {@code VIDOCQ_CONFIG_DIR} names where its external file is; empty otherwise. For a tool that starts the
     * application in another JVM.
     */
    public static Optional<ExternalFileConfigSource> named(UnaryOperator<String> system) {
        boolean named = system.apply(FILE_PROPERTY) != null || system.apply(DIR_PROPERTY) != null
                || System.getenv(DIR_VARIABLE) != null;
        return named ? Optional.of(new ExternalFileConfigSource(locate(system, CURRENT_DIRECTORY))) : Optional.empty();
    }

    /**
     * The source an application started in {@code workingDir}, with the system properties {@code system} gives and the
     * environment and {@code java.home} of this JVM, reads: the whole search above, its relative paths, {@code conf/}
     * among them, resolved from {@code workingDir}. For a tool that starts the application in another JVM, such as
     * {@code vidocq:dev}, which must see the file the application will read (BUG-20261205-93).
     */
    public static ExternalFileConfigSource asApplicationReads(UnaryOperator<String> system, Path workingDir) {
        return new ExternalFileConfigSource(locate(system, workingDir));
    }

    /**
     * Refuses the start when {@code vidocq.config.file} names no file that can be read: the application would run on
     * other settings than the ones it was given (BUG-20261205-20). Checked once, before the sources are made: with a
     * {@link io.vidocq.runtime.spi.config.ConfigSourceProvider}, the source that reads the file is not this one.
     *
     * @throws IllegalStateException when the file is missing or cannot be read
     */
    public static void requireNamedFile() {
        String named = System.getProperty(FILE_PROPERTY);
        if (named == null || named.isBlank()) {
            return;
        }
        Path file = Path.of(named).toAbsolutePath();
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
            throw new IllegalStateException(FILE_PROPERTY + " names " + file + ", which is not a file that can be read");
        }
    }

    @Override
    public String getName() {
        return resolvedFile == null
                ? "ExternalFile(absent)"
                : "ExternalFile(" + resolvedFile + ")";
    }

    @Override
    public int getOrdinal() {
        return 250;
    }

    @Override
    public String getValue(String key) {
        return properties.getProperty(key);
    }

    @Override
    public Set<String> getPropertyNames() {
        Set<String> names = new HashSet<>();
        for (Object k : properties.keySet()) {
            names.add(String.valueOf(k));
        }
        return Collections.unmodifiableSet(names);
    }

    /** The search above; a relative path is resolved from {@code workingDir}, the directory of the application. */
    private static Path locate(UnaryOperator<String> system, Path workingDir) {
        String named = system.apply(FILE_PROPERTY);
        if (named != null && !named.isBlank()) {
            Path file = workingDir.resolve(named);
            return Files.isRegularFile(file) ? file : null;
        }
        String sysDir = system.apply(DIR_PROPERTY);
        if (sysDir != null && !sysDir.isBlank()) {
            return resolveOrNull(workingDir.resolve(sysDir));
        }
        String envDir = System.getenv(DIR_VARIABLE);
        if (envDir != null && !envDir.isBlank()) {
            return resolveOrNull(workingDir.resolve(envDir));
        }
        // jlink convention: ${java.home}/conf — the image runtime embeds
        // conf/ sibling of bin/.
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isBlank()) {
            Path candidate = Path.of(javaHome).resolve("conf");
            Path file = resolveOrNull(candidate);
            if (file != null) return file;
        }
        return resolveOrNull(workingDir.resolve("conf"));
    }

    private static Path resolveOrNull(Path dir) {
        if (dir == null) return null;
        Path file = dir.resolve(FILE_NAME);
        return Files.isRegularFile(file) ? file : null;
    }

    private static Properties load(Path file) {
        Properties props = new Properties();
        if (file == null) return props;
        try (InputStream is = Files.newInputStream(file)) {
            PropertiesFiles.load(props, is);
            LOG.log(System.Logger.Level.INFO,
                    "Loaded external config from " + file + " (" + props.size() + " entries)");
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Failed to load external config " + file, e);
        }
        return props;
    }
}
