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
package io.vidocq.runtime.core.config.sources;

import org.eclipse.microprofile.config.spi.ConfigSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * MicroProfile {@link ConfigSource} that reads the {@code vidocq.properties} of a deployment, outside the application:
 * an operator overrides the files of the application with it, without a rebuild (BUG-20261204-30).
 *
 * <p>It is the file {@code -Dvidocq.config.file} names ({@code vidocq run --config}), which the runtime requires to
 * exist ({@link #requireNamedFile()}), else the {@code vidocq.properties} of a directory. The directory is
 * {@code -Dvidocq.config.dir}, else {@code VIDOCQ_CONFIG_DIR}, else {@code ./conf} of the working directory. A
 * directory that is set and holds no {@code vidocq.properties} gives no file: the next ones are not tried. The
 * {@code conf/} of {@code java.home} is never read: it belongs to the JDK, and whoever can write there would change
 * every application started on it (BUG-20261221-46). A jlink image started from its own directory reads its
 * {@code conf/} as the working directory's.</p>
 *
 * <p><b>Ordinal 250</b>: below the system properties (400) and the environment (300), above
 * {@link VidocqPropertiesConfigSource} (105), {@link ApplicationPropertiesConfigSource} and
 * {@code microprofile-config.properties} (100). The file is read once, when the source is created.</p>
 */
public final class ExternalFileConfigSource implements ConfigSource {

    private static final System.Logger LOG = System.getLogger(ExternalFileConfigSource.class.getName());

    private static final int ORDINAL = 250;
    private static final String FILE_NAME = "vidocq.properties";
    private static final String FILE_PROPERTY = "vidocq.config.file";

    /** The file read, {@code null} when there is none. */
    private final Path file;
    private final Map<String, String> values;

    /** Reads the external file this JVM is started with, if there is one, and logs where it was found. */
    public ExternalFileConfigSource() {
        this(locate());
        if (file != null) {
            LOG.log(System.Logger.Level.INFO, "Loaded external config from {0} ({1} entries)", file, values.size());
        }
    }

    /**
     * Reads a file, without a log line.
     *
     * @param file the file to read, {@code null} for none
     */
    public ExternalFileConfigSource(Path file) {
        this.file = file;
        this.values = file == null ? Map.of() : read(file);
    }

    /** The external file this JVM is started with, {@code null} when there is none. */
    static Path locate() {
        return locate(System::getProperty, System::getenv, Path.of(""));
    }

    /**
     * The external file, {@code null} when there is none.
     *
     * @param system      gives a system property
     * @param environment gives an environment variable
     * @param workingDir  the directory of the application: {@code ./conf} is in it, and a relative
     *                    {@code vidocq.config.file} or {@code vidocq.config.dir} is resolved from it (BUG-20261205-93)
     */
    public static Path locate(UnaryOperator<String> system, UnaryOperator<String> environment, Path workingDir) {
        String file = system.apply(FILE_PROPERTY);
        if (file != null && !file.isBlank()) {
            return existing(workingDir.resolve(file));
        }
        String named = system.apply("vidocq.config.dir");
        if (named == null || named.isBlank()) {
            named = environment.apply("VIDOCQ_CONFIG_DIR");
        }
        if (named != null && !named.isBlank()) {
            return fileIn(workingDir.resolve(named));
        }
        // Not ${java.home}/conf: that directory belongs to the JDK, not to the application (BUG-20261221-46).
        return fileIn(workingDir.resolve("conf"));
    }

    /**
     * Refuses the start when {@code vidocq.config.file} names no file that can be read: the application would run on
     * other settings than the ones it was given (BUG-20261205-20). Checked once, before the configuration is built.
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

    private static Path fileIn(Path directory) {
        return existing(directory.resolve(FILE_NAME));
    }

    private static Path existing(Path file) {
        return Files.isRegularFile(file) ? file : null;
    }

    private static Map<String, String> read(Path file) {
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            PropertiesFiles.load(properties, in);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Failed to load external config " + file, e);
        }
        return properties.stringPropertyNames().stream()
                .collect(Collectors.toUnmodifiableMap(key -> key, properties::getProperty));
    }

    @Override
    public String getName() {
        return "ExternalFile(" + (file == null ? "absent" : file) + ")";
    }

    @Override
    public int getOrdinal() {
        return ORDINAL;
    }

    @Override
    public String getValue(String key) {
        return key == null ? null : values.get(key);
    }

    @Override
    public Set<String> getPropertyNames() {
        return values.keySet();
    }

    @Override
    public Map<String, String> getProperties() {
        return values;
    }
}
