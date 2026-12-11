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
package io.vidocq.chappe.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A {@code 304} of {@link StaticFileHandler} carries the fields of the {@code 200} it stands for that RFC 9110 §15.4.5
 * asks for ({@code ETag}, {@code Cache-Control}, {@code Vary}), and every {@code If-None-Match} line counts
 * (BUG-20261210-142).
 */
class StaticFileHandlerNotModifiedTest {

    private static final String CACHE_CONTROL = "max-age=3600";

    @TempDir
    Path root;

    @Test
    void aNotModifiedOfACachedFileCarriesItsETagAndCacheControl() throws Exception {
        Files.writeString(root.resolve("a.txt"), "hello");
        var handler = handler(true, false);
        Response ok = handler.handle(get("/a.txt"));
        String etag = ok.headers().firstOrNull("ETag");
        assertNotNull(etag);

        Response notModified = handler.handle(get("/a.txt", "If-None-Match", etag));

        assertEquals(304, notModified.status().code());
        assertEquals(etag, notModified.headers().firstOrNull("ETag"));
        assertEquals(CACHE_CONTROL, notModified.headers().firstOrNull("Cache-Control"));
        assertNull(notModified.headers().firstOrNull("Vary"), "the 200 does not vary");
    }

    @Test
    void aNotModifiedOfAFileFromItsSourceCarriesCacheControlAndLastModified() throws Exception {
        Files.writeString(root.resolve("a.txt"), "hello");
        var handler = handler(false, false);
        Response ok = handler.handle(get("/a.txt"));
        String lastModified = ok.headers().firstOrNull("Last-Modified");
        assertNotNull(lastModified);

        Response notModified = handler.handle(get("/a.txt", "If-Modified-Since", lastModified));

        assertEquals(304, notModified.status().code());
        assertEquals(CACHE_CONTROL, notModified.headers().firstOrNull("Cache-Control"));
        assertEquals(lastModified, notModified.headers().firstOrNull("Last-Modified"), "the only validator");
    }

    @Test
    void everyIfNoneMatchLineCounts() throws Exception {
        Files.writeString(root.resolve("a.txt"), "hello");
        var handler = handler(true, false);
        String etag = handler.handle(get("/a.txt")).headers().firstOrNull("ETag");

        Response notModified =
                handler.handle(get("/a.txt", "If-None-Match", "\"other\"", "If-None-Match", "W/\"x\", " + etag));

        assertEquals(304, notModified.status().code());
    }

    @Test
    void aFileThatMayBeServedPrecompressedVariesOnAcceptEncodingIn200And304() throws Exception {
        Files.writeString(root.resolve("a.txt"), "hello");
        Files.write(root.resolve("a.txt.gz"), new byte[] {0x1f, (byte) 0x8b});
        for (boolean cached : new boolean[] {false, true}) {
            var handler = handler(cached, true);
            Response ok = handler.handle(get("/a.txt", "Accept-Encoding", "identity"));
            assertEquals(200, ok.status().code());
            assertFalse(ok.headers().contains("Content-Encoding"));
            assertEquals("Accept-Encoding", ok.headers().firstOrNull("Vary"), "200, cached=" + cached);

            Response notModified = cached
                    ? handler.handle(get(
                            "/a.txt",
                            "Accept-Encoding",
                            "identity",
                            "If-None-Match",
                            ok.headers().firstOrNull("ETag")))
                    : handler.handle(get(
                            "/a.txt",
                            "Accept-Encoding",
                            "identity",
                            "If-Modified-Since",
                            ok.headers().firstOrNull("Last-Modified")));

            assertEquals(304, notModified.status().code(), "cached=" + cached);
            assertEquals("Accept-Encoding", notModified.headers().firstOrNull("Vary"), "304, cached=" + cached);
        }
    }

    private Handler handler(boolean cached, boolean precompressed) {
        return StaticFileHandler.builder()
                .addPath(root)
                .cacheControl(CACHE_CONTROL)
                .cacheInMemory(cached)
                .preferPrecompressed(precompressed)
                .build();
    }

    private static Request get(String path, String... namesAndValues) {
        var headers = Headers.builder();
        for (int i = 0; i < namesAndValues.length; i += 2) headers.add(namesAndValues[i], namesAndValues[i + 1]);
        return new GetRequest(path, headers.build());
    }

    /** A {@code GET} of a path, with the headers given. */
    private record GetRequest(String path, Headers headers) implements Request {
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
