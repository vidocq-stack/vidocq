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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Filter;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A {@code 304} of {@link StaticFileHandler} carries the fields of the {@code 200} it stands for that RFC 9110 §15.4.5
 * asks for ({@code ETag}, {@code Cache-Control}, {@code Vary}), and every {@code If-None-Match} line counts
 * (BUG-20261210-142). Every answer that may depend on {@code Accept-Encoding} says so, and a sidecar is validated as
 * a file is (BUG-20261211-16 to -18).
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

    /**
     * With {@code preferPrecompressed}, the answer of a path that has a sidecar depends on {@code Accept-Encoding}, also
     * when it is the SPA fallback, a clean URL or the 404 page: without {@code Vary}, a shared cache served the
     * fallback to a client that accepts the sidecar (BUG-20261211-16).
     */
    @Test
    void theFallbacksOfAPathThatMayBeServedPrecompressedVaryOnAcceptEncoding() throws Exception {
        Files.writeString(root.resolve("index.html"), "<html>");
        Files.writeString(root.resolve("missing.html"), "missing");
        Files.writeString(root.resolve("admin.html"), "admin");
        Files.write(root.resolve("app.js.br"), new byte[] {1, 2});
        var spa = StaticFileHandler.builder()
                .addPath(root)
                .preferPrecompressed(true)
                .spaFallback("/index.html")
                .build();
        var notFound = StaticFileHandler.builder()
                .addPath(root)
                .preferPrecompressed(true)
                .notFoundFile("/missing.html")
                .build();
        var cleanUrls = StaticFileHandler.builder()
                .addPath(root)
                .preferPrecompressed(true)
                .cleanUrls(true)
                .build();
        var bare = StaticFileHandler.builder()
                .addPath(root)
                .preferPrecompressed(true)
                .build();

        assertVaries(spa.handle(get("/app.js")), 200, "SPA fallback");
        assertVaries(notFound.handle(get("/app.js")), 404, "404 page");
        assertVaries(cleanUrls.handle(get("/admin")), 200, "clean URL");
        assertVaries(bare.handle(get("/app.js")), 404, "404");
    }

    /**
     * A sidecar is validated as the file it stands for is: by its {@code Last-Modified} and an {@code ETag} of its own,
     * and a conditional request of it gets {@code 304}. It got the whole sidecar again (BUG-20261211-18).
     */
    @Test
    void aSidecarAnswersAConditionalRequest() throws Exception {
        Files.writeString(root.resolve("a.txt"), "hello");
        Files.write(root.resolve("a.txt.gz"), new byte[] {0x1f, (byte) 0x8b});
        var handler = handler(false, true);
        Response ok = handler.handle(get("/a.txt", "Accept-Encoding", "gzip"));
        assertEquals("gzip", ok.headers().firstOrNull("Content-Encoding"));
        String etag = ok.headers().firstOrNull("ETag");
        String lastModified = ok.headers().firstOrNull("Last-Modified");
        assertNotNull(etag, "a sidecar has an ETag");
        assertNotNull(lastModified);

        Response byEtag = handler.handle(get("/a.txt", "Accept-Encoding", "gzip", "If-None-Match", etag));
        Response byDate = handler.handle(get("/a.txt", "Accept-Encoding", "gzip", "If-Modified-Since", lastModified));

        for (Response notModified : new Response[] {byEtag, byDate}) {
            assertEquals(304, notModified.status().code());
            assertEquals(etag, notModified.headers().firstOrNull("ETag"));
            assertEquals(lastModified, notModified.headers().firstOrNull("Last-Modified"));
            assertEquals("Accept-Encoding", notModified.headers().firstOrNull("Vary"));
            assertEquals(CACHE_CONTROL, notModified.headers().firstOrNull("Cache-Control"));
        }
        Response otherTag = handler.handle(get("/a.txt", "Accept-Encoding", "gzip", "If-None-Match", "\"other\""));
        assertEquals(200, otherTag.status().code());
    }

    /**
     * {@code If-Modified-Since} is ignored when the request has {@code If-None-Match} (RFC 9110 §13.1.3): a tag that
     * does not match asks for the whole file, whatever the date. It got {@code 304} (BUG-20261211-18).
     */
    @Test
    void ifModifiedSinceIsIgnoredWithIfNoneMatch() throws Exception {
        Files.writeString(root.resolve("a.txt"), "hello");
        var handler = handler(false, false);
        String lastModified = handler.handle(get("/a.txt")).headers().firstOrNull("Last-Modified");

        Response response =
                handler.handle(get("/a.txt", "If-None-Match", "\"stale\"", "If-Modified-Since", lastModified));

        assertEquals(200, response.status().code());
    }

    /**
     * Behind {@link Filter#gzip()}, the {@code 304} of a compressed {@code 200} carries the weak {@code ETag} and the
     * {@code Vary} that {@code 200} had: it kept the strong tag and had no {@code Vary}, which a cache could not match
     * with its stored response (RFC 9111 §4.3.4, BUG-20261211-17). The {@code 304} of an uncompressed {@code 200} is
     * left as it is.
     */
    @Test
    void theNotModifiedOfACompressedResponseCarriesItsWeakETagAndVary() throws Exception {
        Files.writeString(root.resolve("big.txt"), "x".repeat(4096));
        Files.writeString(root.resolve("small.txt"), "x");
        var handler = Filter.gzip().apply(handler(true, false));

        Response ok = handler.handle(get("/big.txt", "Accept-Encoding", "gzip"));
        String etag = ok.headers().firstOrNull("ETag");
        assertTrue(etag.startsWith("W/"), etag);
        assertEquals("Accept-Encoding", ok.headers().firstOrNull("Vary"));
        Response notModified = handler.handle(get("/big.txt", "Accept-Encoding", "gzip", "If-None-Match", etag));
        assertEquals(304, notModified.status().code());
        assertEquals(etag, notModified.headers().firstOrNull("ETag"));
        assertEquals("Accept-Encoding", notModified.headers().firstOrNull("Vary"));

        Response small = handler.handle(get("/small.txt", "Accept-Encoding", "gzip"));
        String strong = small.headers().firstOrNull("ETag");
        assertFalse(strong.startsWith("W/"), strong);
        Response smallNotModified =
                handler.handle(get("/small.txt", "Accept-Encoding", "gzip", "If-None-Match", strong));
        assertEquals(304, smallNotModified.status().code());
        assertEquals(strong, smallNotModified.headers().firstOrNull("ETag"));
        assertNull(smallNotModified.headers().firstOrNull("Vary"), "the 200 did not vary");
    }

    /**
     * Behind {@link Filter#gzip()}, the {@code 304} of a sidecar keeps the strong {@code ETag} of its {@code 200}: the
     * filter never compressed it. It weakened it, as for a {@code 304} of its own compression, so a cache held a
     * {@code 200} tagged {@code "…-br"} and got a {@code 304} tagged {@code W/"…-br"} (BUG-20261211-52).
     */
    @Test
    void behindTheGzipFilterTheNotModifiedOfASidecarKeepsItsETag() throws Exception {
        Files.writeString(root.resolve("app.js"), "x".repeat(4096));
        Files.write(root.resolve("app.js.br"), new byte[] {1, 2, 3});
        var handler = Filter.gzip().apply(handler(false, true));
        Response ok = handler.handle(get("/app.js", "Accept-Encoding", "br, gzip"));
        assertEquals("br", ok.headers().firstOrNull("Content-Encoding"));
        String etag = ok.headers().firstOrNull("ETag");
        assertFalse(etag.startsWith("W/"), etag);

        Response byDate = handler.handle(get(
                "/app.js",
                "Accept-Encoding",
                "br, gzip",
                "If-Modified-Since",
                ok.headers().firstOrNull("Last-Modified")));
        Response byEtag = handler.handle(get("/app.js", "Accept-Encoding", "br, gzip", "If-None-Match", etag));

        for (Response notModified : new Response[] {byDate, byEtag}) {
            assertEquals(304, notModified.status().code());
            assertEquals(etag, notModified.headers().firstOrNull("ETag"));
        }
    }

    /**
     * The {@code ETag} of a sidecar names its bytes: a sidecar of other bytes with the same size and modification time
     * (a jar built with a fixed {@code outputTimestamp}, whose entry times keep the second only) gets another tag. Made
     * of the time, the size and the coding, the tag stayed the same and a cache revalidated its stale copy with a
     * {@code 304} (BUG-20261211-53).
     */
    @Test
    void theETagOfASidecarNamesItsBytes() throws Exception {
        Files.writeString(root.resolve("app.js"), "app");
        Path sidecar = root.resolve("app.js.gz");
        var time = java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L);
        Files.write(sidecar, new byte[] {0x1f, (byte) 0x8b, 1});
        Files.setLastModifiedTime(sidecar, time);
        String before = handler(false, true)
                .handle(get("/app.js", "Accept-Encoding", "gzip"))
                .headers()
                .firstOrNull("ETag");

        Files.write(sidecar, new byte[] {0x1f, (byte) 0x8b, 2});
        Files.setLastModifiedTime(sidecar, time);
        String after = handler(false, true)
                .handle(get("/app.js", "Accept-Encoding", "gzip"))
                .headers()
                .firstOrNull("ETag");

        assertNotNull(before);
        assertNotEquals(before, after);
    }

    /**
     * A file and a sidecar are tagged by the first 8 bytes of the SHA-256 of their bytes, in hex, the sidecar with its
     * coding after them: a digest a security review does not flag (BUG-20261211-53).
     */
    @Test
    void aFileAndASidecarAreTaggedByTheSha256OfTheirBytes() throws Exception {
        byte[] file = "hello".getBytes(StandardCharsets.US_ASCII);
        byte[] gzipped = {0x1f, (byte) 0x8b, 7};
        Files.write(root.resolve("a.txt"), file);
        Files.write(root.resolve("b.txt"), file);
        Files.write(root.resolve("b.txt.gz"), gzipped);

        String cached = handler(true, false).handle(get("/a.txt")).headers().firstOrNull("ETag");
        String sidecar = handler(false, true)
                .handle(get("/b.txt", "Accept-Encoding", "gzip"))
                .headers()
                .firstOrNull("ETag");

        assertEquals("\"" + sha256Prefix(file) + "\"", cached);
        assertEquals("\"" + sha256Prefix(gzipped) + "-gzip\"", sidecar);
    }

    private static String sha256Prefix(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        return HexFormat.of().formatHex(digest, 0, 8);
    }

    private static void assertVaries(Response response, int status, String what) {
        assertEquals(status, response.status().code(), what);
        assertEquals("Accept-Encoding", response.headers().firstOrNull("Vary"), what);
    }

    private Handler handler(boolean cached, boolean precompressed) {
        return StaticFileHandler.builder()
                .addPath(root)
                .cacheControl(CACHE_CONTROL)
                .cacheInMemory(cached)
                .preferPrecompressed(precompressed)
                .build();
    }

    /** A {@code GET} of {@code path} with the headers given, as names and values. */
    static Request get(String path, String... namesAndValues) {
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
