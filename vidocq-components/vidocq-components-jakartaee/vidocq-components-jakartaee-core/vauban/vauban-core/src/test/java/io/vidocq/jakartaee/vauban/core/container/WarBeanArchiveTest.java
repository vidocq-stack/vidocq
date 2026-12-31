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
package io.vidocq.jakartaee.vauban.core.container;

import io.vidocq.jakartaee.vauban.core.container.beansxml.AnnotatedFixture;
import io.vidocq.jakartaee.vauban.core.container.beansxml.PlainFixture;
import jakarta.enterprise.inject.se.SeContainerInitializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bean archive a WAR holds, {@code WEB-INF/classes}, when the server serves it from the WAR file: its classes are
 * not at the root of the archive, and Open Liberty names its entries {@code wsjar:file:/…/shop.war!/…}
 * (BUG-20261204-82).
 */
class WarBeanArchiveTest {

    private static final String CLASSES = "WEB-INF/classes/";
    private static final String PROCESSED_MARKER = "META-INF/vauban-beans.list";

    @TempDir
    Path tmp;

    /** Serves {@code WEB-INF/classes} of a WAR alone, naming the resources with {@code scheme}. */
    private static final class WarLoader extends URLClassLoader {
        private final String scheme;

        WarLoader(Path war, String scheme) throws IOException {
            super(new URL[]{URI.create("jar:" + war.toUri() + "!/" + CLASSES).toURL()},
                    WarBeanArchiveTest.class.getClassLoader());
            this.scheme = scheme;
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            var renamed = new ArrayList<URL>();
            for (var url : Collections.list(findResources(name))) {
                renamed.add(URL.of(URI.create(url.toString().replaceFirst("^jar:", scheme + ":")), handlerOf(url)));
            }
            return Collections.enumeration(renamed);
        }

        private static URLStreamHandler handlerOf(URL served) {
            return new URLStreamHandler() {
                @Override
                protected URLConnection openConnection(URL url) throws IOException {
                    return served.openConnection();
                }
            };
        }
    }

    @Test
    @DisplayName("initialize() finds the beans of WEB-INF/classes, whatever scheme the server names them with")
    void discovery() throws Exception {
        for (var scheme : List.of("jar", "wsjar")) {
            try (var loader = new WarLoader(war(scheme, AnnotatedFixture.class, PlainFixture.class), scheme);
                 var container = SeContainerInitializer.newInstance().setClassLoader(loader).initialize()) {
                assertTrue(container.select(AnnotatedFixture.class).isResolvable(), scheme);
                assertFalse(container.select(PlainFixture.class).isResolvable(), scheme + ": an annotated archive");
            }
        }
    }

    @Test
    @DisplayName("addPackages finds the classes of a package of WEB-INF/classes")
    void addedPackage() throws Exception {
        for (var scheme : List.of("jar", "wsjar")) {
            try (var loader = new WarLoader(war(scheme, AnnotatedFixture.class, PlainFixture.class), scheme)) {
                var builder = VaubanContainer.builder().classLoader(loader)
                        .scanSyntheticArchivePackage(AnnotatedFixture.class.getPackageName(), false);

                assertEquals(List.of(AnnotatedFixture.class.getName(), PlainFixture.class.getName()),
                        builder.beanClassNames().stream().distinct().sorted().toList(), scheme);
            }
        }
    }

    @Test
    @DisplayName("a WAR the Vauban build step indexed is left to its index")
    void processedWar() throws Exception {
        var scanned = new ArrayList<String>();
        var unprocessed = war("unprocessed", AnnotatedFixture.class);
        try (var loader = new WarLoader(unprocessed, "wsjar")) {
            VaubanContainer.builder().classLoader(loader)
                    .scanUnprocessedBeanArchives(archive -> scanned.add(archive.toString()));
        }
        assertEquals(1, scanned.size(), scanned::toString);
        assertTrue(scanned.getFirst().endsWith("unprocessed.war!/" + CLASSES), scanned::toString);

        scanned.clear();
        try (var loader = new WarLoader(war("processed", PROCESSED_MARKER, AnnotatedFixture.class), "wsjar")) {
            VaubanContainer.builder().classLoader(loader)
                    .scanUnprocessedBeanArchives(archive -> scanned.add(archive.toString()));
        }
        assertEquals(List.of(), scanned);
    }

    private Path war(String name, Class<?>... types) throws IOException {
        return war(name, null, types);
    }

    private Path war(String name, String marker, Class<?>... types) throws IOException {
        var war = tmp.resolve(name + ".war");
        try (var zip = new JarOutputStream(Files.newOutputStream(war))) {
            add(zip, CLASSES + "META-INF/beans.xml", new byte[0]);
            add(zip, CLASSES + AnnotatedFixture.class.getPackageName().replace('.', '/') + "/", new byte[0]);
            if (marker != null) {
                add(zip, CLASSES + marker, new byte[0]);
            }
            for (var type : types) {
                var entry = type.getName().replace('.', '/') + ".class";
                try (var in = type.getClassLoader().getResourceAsStream(entry)) {
                    add(zip, CLASSES + entry, in.readAllBytes());
                }
            }
        }
        return war;
    }

    private static void add(JarOutputStream zip, String entry, byte[] content) throws IOException {
        zip.putNextEntry(new JarEntry(entry));
        zip.write(content);
        zip.closeEntry();
    }
}
