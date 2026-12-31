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

import jakarta.enterprise.context.Dependent;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The scan reads {@code META-INF/vauban-beans.list} from a jar while another loader on the same jar closes, as two
 * modules of a parallel build do. A {@link URLClassLoader} hands out the JDK's cached jar file, shared by every
 * reader of the JVM, and closes it with itself: the scan must read with a jar file of its own (BUG-20261226-20).
 */
@DisplayName("ContainerScanner: a bean list reads on while another loader of its jar closes")
class SharedJarCacheScanTest {

    private static final String BEANS_LIST = "META-INF/vauban-beans.list";
    /** The class name the scan loads first: its loading is where the other loader closes. */
    private static final String GATE = "io.vidocq.jakartaee.vauban.test.gate.Gate";

    @Dependent
    public static class Listed {
        public String id() {
            return "listed";
        }
    }

    /**
     * Serves the bean list of {@code jar}; loading {@link #GATE} tells {@code reading} and waits for
     * {@code closed}, so that the scan is in the middle of its read when the other loader closes.
     */
    private static final class GatedLoader extends ClassLoader {
        private final URL list;
        private final CountDownLatch reading;
        private final CountDownLatch closed;

        GatedLoader(URL list, CountDownLatch reading, CountDownLatch closed) {
            super(SharedJarCacheScanTest.class.getClassLoader());
            this.list = list;
            this.reading = reading;
            this.closed = closed;
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            return BEANS_LIST.equals(name) ? Collections.enumeration(java.util.List.of(list))
                    : super.getResources(name);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (GATE.equals(name)) {
                reading.countDown();
                try {
                    closed.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                throw new ClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
        }
    }

    /**
     * A bean list that the scan cannot read in one buffer: the gate first, comments longer than a reader's buffer
     * (compressed in the jar), then the listed bean.
     */
    private static Path jarWithList(Path file) throws IOException {
        var list = new StringBuilder(GATE).append('\n');
        for (int i = 0; i < 4_000; i++) {
            list.append("# padding line ").append(i).append(" that keeps the bean below out of the first buffer\n");
        }
        list.append(Listed.class.getName()).append('\n');
        try (var out = new JarOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new JarEntry(BEANS_LIST));
            out.write(list.toString().getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return file;
    }

    @Test
    @DisplayName("another loader of the jar that closes during the read leaves the read whole")
    void anotherLoaderClosingDuringTheRead(@TempDir Path dir) throws Exception {
        var jar = jarWithList(dir.resolve("listed.jar"));
        var list = URI.create("jar:" + jar.toUri() + "!/" + BEANS_LIST).toURL();
        var reading = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var builder = VaubanContainer.builder().classLoader(new GatedLoader(list, reading, closed));

        var scan = CompletableFuture.supplyAsync(builder::scanClasspath);
        reading.await();
        // The other module's loader: it reads a resource of the jar, then closes, as a build step ends.
        try (var other = new URLClassLoader(new URL[]{jar.toUri().toURL()}, null);
             var in = other.getResourceAsStream(BEANS_LIST)) {
            in.readNBytes(1);
        } finally {
            closed.countDown();
        }

        try (var container = scan.join().build()) {
            assertEquals("listed", container.select(Listed.class).id());
        }
    }
}
