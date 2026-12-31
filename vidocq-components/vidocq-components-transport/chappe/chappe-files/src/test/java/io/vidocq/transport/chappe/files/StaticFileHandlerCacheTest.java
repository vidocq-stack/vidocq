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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarEntry;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The in-memory cache of {@link StaticFileHandler} keys a file once, whatever alias of its path a request uses, and
 * holds a bounded number of entries and bytes (BUG-20261210-2).
 */
class StaticFileHandlerCacheTest {

    @TempDir
    Path root;

    @Test
    void anAliasOfACachedPathIsServedFromTheSameEntry() throws Exception {
        Files.writeString(root.resolve("a.txt"), "first");
        var handler = cachingHandler();
        assertEquals("first", text(handler.handle(get("/a.txt"))));

        Files.writeString(root.resolve("a.txt"), "second");

        for (String alias : new String[] {"/./a.txt", "/.//a.txt", "//a.txt", "/././a.txt"}) {
            assertEquals("first", text(handler.handle(get(alias))), alias + " must hit the entry of /a.txt");
        }
    }

    @Test
    void aFileInAFolderIsCachedOnceWhateverItsAlias() throws Exception {
        Files.createDirectory(root.resolve("css"));
        Files.writeString(root.resolve("css/site.css"), "first");
        var handler = cachingHandler();
        assertEquals("first", text(handler.handle(get("/css/./site.css"))));

        Files.writeString(root.resolve("css/site.css"), "second");

        assertEquals("first", text(handler.handle(get("/css/site.css"))));
        assertEquals("first", text(handler.handle(get("/css//site.css"))));
    }

    @Test
    void theCacheStopsTakingEntriesAtItsCount() throws Exception {
        var handler = cachingHandler();
        for (int i = 0; i < StaticFileHandler.MAX_CACHE_ENTRIES; i++) {
            Files.writeString(root.resolve(i + ".txt"), "x");
            assertTrue(handler.handle(get("/" + i + ".txt")).headers().contains("ETag"), "entry " + i);
        }
        Files.writeString(root.resolve("past.txt"), "first");

        Response past = handler.handle(get("/past.txt"));

        assertEquals(200, past.status().code());
        assertFalse(past.headers().contains("ETag"), "a file past the count is served from its source");
        Files.writeString(root.resolve("past.txt"), "second");
        assertEquals("second", text(handler.handle(get("/past.txt"))), "and is not kept");
    }

    @Test
    void theCacheStopsTakingEntriesAtItsSize() throws Exception {
        var handler = cachingHandler();
        byte[] full = new byte[64 * 1024];
        long entries = StaticFileHandler.MAX_CACHE_BYTES / full.length;
        for (int i = 0; i < entries; i++) {
            Files.write(root.resolve(i + ".bin"), full);
            assertTrue(handler.handle(get("/" + i + ".bin")).headers().contains("ETag"), "entry " + i);
        }
        Files.writeString(root.resolve("past.txt"), "x");

        Response past = handler.handle(get("/past.txt"));

        assertEquals(200, past.status().code());
        assertFalse(past.headers().contains("ETag"), "a file past the size is served from its source");
    }

    /**
     * An alias resolves as its canonical path does: a class path source does not find {@code ./x.txt} where the file
     * system does, so resolving the alias as it came would fill the entry of {@code /x.txt} from the file system,
     * which comes second.
     */
    @Test
    void anAliasKeepsThePriorityOfTheSources() throws Exception {
        Path jar = root.resolve("app.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("static/x.txt"));
            out.write("from-classpath".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        Path folder = Files.createDirectory(root.resolve("public"));
        Files.writeString(folder.resolve("x.txt"), "from-filesystem");
        try (var loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null)) {
            for (boolean cached : new boolean[] {false, true}) {
                Handler handler = StaticFileHandler.builder()
                        .addClasspath(loader, "static")
                        .addPath(folder)
                        .cacheInMemory(cached)
                        .build();

                assertEquals("from-classpath", text(handler.handle(get("/./x.txt"))), "alias, cached=" + cached);
                assertEquals("from-classpath", text(handler.handle(get("/x.txt"))), "path, cached=" + cached);
            }
        }
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "a.txt|a.txt",
                "css/a.css|css/a.css",
                "./a.txt|a.txt",
                ".//a.txt|a.txt",
                "/a.txt|a.txt",
                "a//b/./c|a/b/c",
                "dir/|dir/",
                "dir/.|dir/",
                "dir//|dir/",
                "./|''",
                ".|''",
                "''|''",
                ".well-known/x|.well-known/x",
                "a/.b|a/.b"
            })
    void theCanonicalPathDropsEmptyAndDotSegments(String relative, String key) {
        assertEquals(key, StaticFileHandler.canonicalPath(relative));
    }

    private Handler cachingHandler() {
        return StaticFileHandler.builder().addPath(root).cacheInMemory(true).build();
    }

    private static String text(Response response) throws IOException {
        try (InputStream in = response.body().asInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Request get(String path) {
        return new GetRequest(path);
    }

    /** A {@code GET} of a path, with no header. */
    private record GetRequest(String path) implements Request {
        @Override
        public HttpMethod method() {
            return HttpMethod.GET;
        }

        @Override
        public URI uri() {
            return URI.create("http://localhost");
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
            return Headers.builder().build();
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
