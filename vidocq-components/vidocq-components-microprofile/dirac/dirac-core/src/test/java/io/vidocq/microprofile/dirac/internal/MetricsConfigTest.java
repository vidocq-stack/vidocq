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
package io.vidocq.microprofile.dirac.internal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The {@code mp.metrics.*} keys without MicroProfile Config: the system properties, then the
 * {@code META-INF/microprofile-config.properties} of the context class loader. {@link MicroProfileConfigTest} reads
 * them with MicroProfile Config.
 */
class MetricsConfigTest {
    private static final String KEY = "mp.metrics.distribution.histogram.buckets";

    private final Thread thread = Thread.currentThread();
    private final ClassLoader previous = thread.getContextClassLoader();

    @AfterEach
    void restore() {
        thread.setContextClassLoader(previous);
        System.clearProperty(KEY);
    }

    @Test
    void readsMicroProfileConfigPropertiesOfTheContextClassLoader(@TempDir Path root) throws IOException {
        try (var loader = configuredBy(root, KEY + "=sizes=4,8\n")) {
            thread.setContextClassLoader(loader);

            assertEquals("sizes=4,8", MetricsConfig.valueWithoutMicroProfileConfig(KEY));
            assertNull(MetricsConfig.valueWithoutMicroProfileConfig("mp.metrics.tags"));
        }
    }

    @Test
    void systemPropertyWinsOverConfigFile(@TempDir Path root) throws IOException {
        System.setProperty(KEY, "sizes=9");
        try (var loader = configuredBy(root, KEY + "=sizes=4\n")) {
            thread.setContextClassLoader(loader);

            assertEquals("sizes=9", MetricsConfig.valueWithoutMicroProfileConfig(KEY));
        }
    }

    @Test
    void unreadableConfigResourcesAreNoValue() {
        thread.setContextClassLoader(new ClassLoader(null) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                throw new IOException("unreadable");
            }
        });

        assertNull(MetricsConfig.valueWithoutMicroProfileConfig(KEY));
    }

    @Test
    void missingContextClassLoaderUsesTheDefiningLoader() {
        thread.setContextClassLoader(null);

        assertNull(MetricsConfig.valueWithoutMicroProfileConfig(KEY));
    }

    /**
     * BUG-20261209-142 (Vidocq/vidocq#1005): the file is read as UTF-8, else as ISO-8859-1, as Ravel and Vidocq read
     * it; a byte order mark at the start is not part of the first key.
     */
    @Test
    void theFileIsReadAsUtf8ElseAsIso88591(@TempDir Path root) throws IOException {
        String cafe = "app=Caf" + (char) 0xE9;
        assertEquals(cafe, tagsIn(root.resolve("utf8"), ("mp.metrics.tags=" + cafe).getBytes(StandardCharsets.UTF_8)));
        assertEquals(cafe, tagsIn(root.resolve("latin1"),
                ("mp.metrics.tags=" + cafe).getBytes(StandardCharsets.ISO_8859_1)));
        assertEquals(cafe, tagsIn(root.resolve("bom"),
                ((char) 0xFEFF + "mp.metrics.tags=" + cafe).getBytes(StandardCharsets.UTF_8)));
    }

    private String tagsIn(Path root, byte[] content) throws IOException {
        Files.write(Files.createDirectories(root.resolve("META-INF")).resolve("microprofile-config.properties"),
                content);
        try (var loader = new URLClassLoader(new URL[] {root.toUri().toURL()}, null)) {
            thread.setContextClassLoader(loader);
            return MetricsConfig.valueWithoutMicroProfileConfig("mp.metrics.tags");
        }
    }

    private static URLClassLoader configuredBy(Path root, String properties) throws IOException {
        var metaInf = Files.createDirectories(root.resolve("META-INF"));
        Files.writeString(metaInf.resolve("microprofile-config.properties"), properties);
        return new URLClassLoader(new URL[] {root.toUri().toURL()}, null);
    }
}
