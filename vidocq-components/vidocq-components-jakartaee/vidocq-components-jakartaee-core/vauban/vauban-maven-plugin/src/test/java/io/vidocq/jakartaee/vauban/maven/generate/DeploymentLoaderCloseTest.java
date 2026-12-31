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
package io.vidocq.jakartaee.vauban.maven.generate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The loader of a freeze closes at its end, while another module of a parallel build may be reading the same jar.
 * It must close only what it opened: never the JDK's cached jar file, which every reader of the JVM shares
 * (BUG-20261226-20).
 */
@DisplayName("ExtensionFreezer: the deployment loader closes only the jar files it opened")
class DeploymentLoaderCloseTest {

    private static final String ENTRY = "META-INF/vauban-beans.list";

    @Test
    @DisplayName("a read of the jar through the JDK's cache goes on after the deployment loader closes")
    void anotherReaderOfTheJarOutlivesTheLoader(@TempDir Path dir) throws IOException {
        var content = new byte[64 * 1024];
        Arrays.fill(content, (byte) '#');
        var jar = dir.resolve("shared.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(ENTRY));
            out.write(content);
            out.closeEntry();
        }
        // Another module's reader: the JDK's cached jar file, which a URL's own stream reads.
        try (var other = URI.create("jar:" + jar.toUri() + "!/" + ENTRY).toURL().openStream()) {
            assertEquals('#', other.read());

            try (var loader = new ExtensionFreezer.DeploymentLoader(new URL[]{jar.toUri().toURL()}, null);
                 var own = loader.getResourceAsStream(ENTRY)) {
                assertEquals(content.length, own.readAllBytes().length);
            }

            var rest = other.readAllBytes();
            assertArrayEquals(Arrays.copyOf(content, content.length - 1), rest);
        }
    }
}
