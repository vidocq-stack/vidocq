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
package io.vidocq.runtime.maven;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The loader of {@code vidocq:generate} closes when its generation ends, while another module of a parallel build
 * may be reading the same dependency jar. It must close only the jar files it opened, never the JDK's cached one,
 * which every reader of the JVM shares (BUG-20261226-21).
 */
@DisplayName("vidocq:generate: its class loader closes only the jar files it opened")
class GenerationClassLoaderTest {

    private static final String ENTRY = "io/vidocq/test/Shared.class";

    private static Path jar(Path file, byte[] content) throws IOException {
        try (var out = new JarOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new JarEntry(ENTRY));
            out.write(content);
            out.closeEntry();
        }
        return file;
    }

    @Test
    @DisplayName("a read of the jar through the JDK's cache goes on after the generation's loader closes")
    void anotherReaderOfTheJarOutlivesTheLoader(@TempDir Path dir) throws IOException {
        var content = new byte[64 * 1024];
        Arrays.fill(content, (byte) 7);
        var jar = jar(dir.resolve("shared.jar"), content);
        // Another module's reader: the JDK's cached jar file, which a URL's own stream reads.
        try (var other = URI.create("jar:" + jar.toUri() + "!/" + ENTRY).toURL().openStream()) {
            assertEquals(7, other.read());

            try (var loader = new GenerationClassLoader(List.of(jar.toUri().toURL()), null);
                 var own = loader.getResourceAsStream(ENTRY)) {
                assertArrayEquals(content, own.readAllBytes());
            }

            assertArrayEquals(Arrays.copyOf(content, content.length - 1), other.readAllBytes());
        }
    }

    @Test
    @DisplayName("a resource the path does not hold is null")
    void absentResource(@TempDir Path dir) throws IOException {
        var jar = jar(dir.resolve("shared.jar"), new byte[]{1});
        try (var loader = new GenerationClassLoader(List.<URL>of(jar.toUri().toURL()), null)) {
            assertNull(loader.getResourceAsStream("io/vidocq/test/Absent.class"));
        }
    }
}
