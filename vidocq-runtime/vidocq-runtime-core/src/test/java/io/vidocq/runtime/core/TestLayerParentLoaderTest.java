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
package io.vidocq.runtime.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** The parent of a test layer's loader: the test JVM's loader, without the resources of the merged outputs. */
@DisplayName("TestLayerParentLoader — the test JVM's loader without the merged outputs")
class TestLayerParentLoaderTest {

    private static final String RESOURCE = "META-INF/probe.properties";

    @TempDir
    Path dir;

    @Test
    @DisplayName("a resource only the merged outputs hold is not found")
    void aResourceOnlyTheOutputsHoldIsNotFound() throws IOException {
        var classes = write(dir.resolve("classes"));

        try (var jvm = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            var parent = new TestLayerParentLoader(jvm, List.of(classes));

            assertNull(parent.getResource(RESOURCE));
            assertEquals(List.of(), Collections.list(parent.getResources(RESOURCE)));
        }
    }

    @Test
    @DisplayName("a resource of a jar stays, and classes load from the test JVM's loader")
    void aResourceOfAJarStays() throws Exception {
        var classes = write(dir.resolve("classes"));
        var jar = dir.resolve("library.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(RESOURCE));
            out.write("library".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        try (var jvm = new URLClassLoader(new URL[] {classes.toUri().toURL(), jar.toUri().toURL()},
                getClass().getClassLoader())) {
            var parent = new TestLayerParentLoader(jvm, List.of(classes));

            assertEquals("jar", parent.getResource(RESOURCE).getProtocol());
            assertEquals(1, Collections.list(parent.getResources(RESOURCE)).size());
            assertSame(getClass(), parent.loadClass(getClass().getName()));
            assertEquals("file", parent.getResource(getClass().getName().replace('.', '/') + ".class").getProtocol());
            assertNull(parent.getResource("META-INF/absent.properties"));
        }
    }

    @Test
    @DisplayName("a URL that names no local file is kept, and a loader that cannot list gives nothing more")
    void aUrlThatNamesNoLocalFileIsKept() throws IOException {
        var classes = dir.resolve("classes");
        var inClasses = classes.resolve(RESOURCE).toUri().toURL();
        var remote = URI.create("file://remote-host/share/probe.properties").toURL();
        var jvm = new ClassLoader(null) {
            @Override
            public URL getResource(String name) {
                return inClasses;
            }

            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                if (name.equals(RESOURCE)) {
                    throw new IOException("unreadable");
                }
                return Collections.enumeration(List.of(remote));
            }
        };
        var parent = new TestLayerParentLoader(jvm, List.of(classes));

        assertNull(parent.getResource(RESOURCE));
        assertEquals(List.of(remote), Collections.list(parent.getResources("other")));
    }

    private static Path write(Path root) throws IOException {
        var file = root.resolve(RESOURCE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "outputs");
        return root;
    }
}
