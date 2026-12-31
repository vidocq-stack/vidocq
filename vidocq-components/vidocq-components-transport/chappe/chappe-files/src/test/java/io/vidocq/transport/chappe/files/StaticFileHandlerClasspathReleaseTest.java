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
package io.vidocq.transport.chappe.files;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A class path resource found outside the static index is looked up through a {@link URLConnection} opened without
 * cache: it holds a file descriptor or a {@link JarFile} of its own. The lookup gave it back to the garbage collector
 * only, so each request left one open, and a busy server ran out of descriptors.
 */
class StaticFileHandlerClasspathReleaseTest {

    private static final String NAME = "static/x.txt";
    private static final byte[] CONTENT = "hello".getBytes(StandardCharsets.UTF_8);
    private static final int REQUESTS = 20;

    @TempDir
    Path root;

    @Test
    void theConnectionOfALookupIsReleased() throws Exception {
        var open = new AtomicInteger();
        URLStreamHandler handler = handlerOf(url -> new StreamConnection(url, open));

        serve(handler, "track");

        assertEquals(0, open.get(), "every stream the lookups opened is closed");
    }

    @Test
    void theJarFileOfALookupIsClosed() throws Exception {
        Path jar = root.resolve("app.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(NAME));
            out.write(CONTENT);
            out.closeEntry();
        }
        URL entry = URI.create("jar:" + jar.toUri() + "!/" + NAME).toURL();
        var open = new AtomicInteger();
        URLStreamHandler handler = handlerOf(url -> new UncachedJarConnection(entry, jar.toFile(), open));

        serve(handler, "trackjar");

        assertEquals(0, open.get(), "every jar file the lookups opened is closed");
    }

    /**
     * A class loader answers a folder of a named module with a URL that ends with a slash: the lookup tells it by
     * that slash alone, and its jar connection, which never connected, has no jar file to give back.
     */
    @Test
    void aJarConnectionToAFolderIsNotOpenedToBeReleased() throws Exception {
        Path jar = root.resolve("app.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("static/dir/"));
            out.closeEntry();
        }
        URL entry = URI.create("jar:" + jar.toUri() + "!/static/dir/").toURL();
        var opened = new AtomicInteger();
        URLStreamHandler handler =
                handlerOf(url -> new UncachedJarConnection(entry, jar.toFile(), new AtomicInteger(), opened));
        URL folder = URL.of(URI.create("trackjar:/static/dir/"), handler);
        ClassLoader loader = new ClassLoader(null) {
            @Override
            protected URL findResource(String name) {
                return NAME.equals(name) ? folder : null;
            }
        };
        Handler files =
                StaticFileHandler.builder().addClasspath(loader, "static").build();

        Response response = files.handle(new GetRequest());

        assertEquals(404, response.status().code());
        assertEquals(0, opened.get(), "no jar file is opened for a folder");
    }

    private static void serve(URLStreamHandler handler, String scheme) throws Exception {
        URL url = URL.of(URI.create(scheme + ":/" + NAME), handler);
        ClassLoader loader = new ClassLoader(null) {
            @Override
            protected URL findResource(String name) {
                return NAME.equals(name) ? url : null;
            }
        };
        Handler files =
                StaticFileHandler.builder().addClasspath(loader, "static").build();
        for (int i = 0; i < REQUESTS; i++) {
            Response response = files.handle(new GetRequest());
            assertEquals(200, response.status().code());
            try (InputStream in = response.body().asInputStream()) {
                assertEquals("hello", new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    private static URLStreamHandler handlerOf(Connections connections) {
        return new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL u) throws IOException {
                return connections.open(u);
            }
        };
    }

    @FunctionalInterface
    private interface Connections {
        URLConnection open(URL url) throws IOException;
    }

    /** Opens its stream when it connects, as a connection to a file does, and counts the streams left open. */
    private static final class StreamConnection extends URLConnection {
        private final AtomicInteger open;
        private InputStream in;

        StreamConnection(URL url, AtomicInteger open) {
            super(url);
            this.open = open;
        }

        @Override
        public void connect() {
            if (connected) return;
            open.incrementAndGet();
            in = new ByteArrayInputStream(CONTENT) {
                private boolean closed;

                @Override
                public void close() {
                    if (!closed) {
                        closed = true;
                        open.decrementAndGet();
                    }
                }
            };
            connected = true;
        }

        @Override
        public InputStream getInputStream() {
            connect();
            return in;
        }

        @Override
        public long getContentLengthLong() {
            connect();
            return CONTENT.length;
        }

        @Override
        public long getLastModified() {
            connect();
            return 0;
        }
    }

    /**
     * Opens a jar file of its own when it does not use caches, and closes it with the stream it returns, as the
     * connection of the JDK does; counts the uncached jar files left open, and every jar file it opens.
     */
    private static final class UncachedJarConnection extends JarURLConnection {
        private final File file;
        private final AtomicInteger open;
        private final AtomicInteger opened;
        private CountedJarFile jarFile;

        UncachedJarConnection(URL entry, File file, AtomicInteger open) throws IOException {
            this(entry, file, open, new AtomicInteger());
        }

        UncachedJarConnection(URL entry, File file, AtomicInteger open, AtomicInteger opened) throws IOException {
            super(entry);
            this.file = file;
            this.open = open;
            this.opened = opened;
        }

        @Override
        public void connect() throws IOException {
            if (connected) return;
            opened.incrementAndGet();
            // A cached connection shares a jar file the JDK keeps open on purpose: only the uncached ones count.
            jarFile = new CountedJarFile(file, getUseCaches() ? new AtomicInteger() : open);
            connected = true;
        }

        @Override
        public JarFile getJarFile() throws IOException {
            connect();
            return jarFile;
        }

        @Override
        public long getContentLengthLong() {
            try {
                return getJarEntry().getSize();
            } catch (IOException _) {
                return -1;
            }
        }

        @Override
        public long getLastModified() {
            return 0;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            connect();
            return new FilterInputStream(jarFile.getInputStream(getJarEntry())) {
                @Override
                public void close() throws IOException {
                    super.close();
                    if (!getUseCaches()) jarFile.close();
                }
            };
        }
    }

    private static final class CountedJarFile extends JarFile {
        private final AtomicInteger open;
        private boolean closed;

        CountedJarFile(File file, AtomicInteger open) throws IOException {
            super(file);
            this.open = open;
            open.incrementAndGet();
        }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                open.decrementAndGet();
            }
            super.close();
        }
    }

    /** A {@code GET /x.txt}. */
    private record GetRequest() implements Request {
        @Override
        public HttpMethod method() {
            return HttpMethod.GET;
        }

        @Override
        public String path() {
            return "/x.txt";
        }

        @Override
        public URI uri() {
            return URI.create("http://localhost/x.txt");
        }

        @Override
        public String query() {
            return null;
        }

        @Override
        public HttpVersion version() {
            return HttpVersion.HTTP_1_1;
        }

        @Override
        public Headers headers() {
            return Headers.empty();
        }

        @Override
        public Body body() {
            return Body.empty();
        }

        @Override
        public Map<String, String> pathParams() {
            return Map.of();
        }

        @Override
        public Map<String, String> queryParams() {
            return Map.of();
        }
    }
}
