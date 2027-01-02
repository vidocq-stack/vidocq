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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.OpenFiles;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A file is opened once, right after its path was checked to lie under the root, and served from that descriptor: a
 * file replaced by a link between the check and the write is not the one that is served, and a file that is open is
 * counted against the places of its request until its body ends (BUG-20270102-06).
 */
class StaticFileHandlerOpenOnceTest {

    private static final String INSIDE = "inside the root";
    private static final String OUTSIDE = "outside the root";

    @TempDir
    Path base;

    private Path root;
    private Path outside;

    @BeforeEach
    void layout() throws IOException {
        root = Files.createDirectory(base.resolve("root"));
        outside = Files.writeString(base.resolve("outside.txt"), OUTSIDE);
        Files.writeString(root.resolve("a.txt"), INSIDE);
    }

    @Test
    void aFileReplacedByALinkToAFileOutsideTheRootAfterItWasFoundIsNotServed() throws Exception {
        assumeTrue(canLink(), "symbolic links are needed");
        Handler files = StaticFileHandler.of(root);
        Response response = files.handle(new GetRequest("/a.txt", OpenFiles.unlimited()));

        replaceByLinkTo(root.resolve("a.txt"), outside);

        assertEquals(INSIDE, text(response), "the body reads the file that was checked, not the link that replaced it");
    }

    @Test
    void aFileRewrittenInPlaceAfterItWasFoundIsServedAsItIsNow() throws Exception {
        Handler files = StaticFileHandler.of(root);
        Response response = files.handle(new GetRequest("/a.txt", OpenFiles.unlimited()));

        Files.writeString(root.resolve("a.txt"), "12345");

        assertEquals("12345", text(response), "the descriptor is of the same file: it reads what the file holds now");
    }

    @Test
    void aSidecarReplacedByALinkAfterItWasFoundIsNotServed() throws Exception {
        assumeTrue(canLink(), "symbolic links are needed");
        Files.writeString(root.resolve("a.txt.gz"), "gz inside");
        Handler files = StaticFileHandler.builder()
                .addPath(root)
                .preferPrecompressed(true)
                .build();
        Request request = new GetRequest("/a.txt", OpenFiles.unlimited()).accepting("gzip");
        Response response = files.handle(request);
        assertEquals("gzip", response.headers().first("Content-Encoding").orElseThrow());

        replaceByLinkTo(root.resolve("a.txt.gz"), outside);

        assertEquals("gz inside", text(response));
    }

    @Test
    void aLinkInsideTheRootToAFileInsideItIsServed() throws Exception {
        assumeTrue(canLink(), "symbolic links are needed");
        Files.createSymbolicLink(root.resolve("latest.txt"), Path.of("a.txt"));
        Handler files = StaticFileHandler.of(root);

        Response response = files.handle(new GetRequest("/latest.txt", OpenFiles.unlimited()));

        assertEquals(200, response.status().code());
        assertEquals(INSIDE, text(response));
        assertTrue(response.headers().first("Content-Type").orElseThrow().startsWith("text/plain"));
    }

    @Test
    void aLinkToAFileOutsideTheRootIsNotServed() throws Exception {
        assumeTrue(canLink(), "symbolic links are needed");
        Files.createSymbolicLink(root.resolve("out.txt"), outside);
        Handler files = StaticFileHandler.of(root);

        assertEquals(
                404,
                files.handle(new GetRequest("/out.txt", OpenFiles.unlimited()))
                        .status()
                        .code());
    }

    @Test
    void aFileIsCountedFromItsOpeningUntilItsBodyIsReleased() throws Exception {
        var permits = new Semaphore(1);
        Handler files = StaticFileHandler.of(root);

        Response first = files.handle(new GetRequest("/a.txt", OpenFiles.of(permits)));

        assertEquals(200, first.status().code());
        assertEquals(0, permits.availablePermits(), "the file is open, and counted, before a byte is written");
        first.body().release();
        assertEquals(1, permits.availablePermits(), "released with its body");
        first.body().release();
        assertEquals(1, permits.availablePermits(), "once");
    }

    @Test
    void aFileIsGivenBackWhenTheStreamOfItsBodyIsClosed() throws Exception {
        var permits = new Semaphore(1);
        Handler files = StaticFileHandler.of(root);

        Response response = files.handle(new GetRequest("/a.txt", OpenFiles.of(permits)));
        assertEquals(INSIDE, text(response));

        assertEquals(1, permits.availablePermits());
    }

    @Test
    void aRequestThatFindsNoPlaceFreeGets503AndHoldsNothing() throws Exception {
        var permits = new Semaphore(1);
        Handler files = StaticFileHandler.of(root);
        Response held = files.handle(new GetRequest("/a.txt", OpenFiles.of(permits)));

        Response refused = files.handle(new GetRequest("/a.txt", OpenFiles.of(permits)));

        assertEquals(503, refused.status().code());
        assertEquals("1", refused.headers().first("Retry-After").orElseThrow());
        assertEquals(0, permits.availablePermits(), "the first file still holds its place, the second took none");
        held.body().release();
        assertEquals(
                200,
                files.handle(new GetRequest("/a.txt", OpenFiles.of(permits)))
                        .status()
                        .code());
    }

    @Test
    void aMissingFileIsNotFoundWhateverThePlaces() throws Exception {
        var none = new Semaphore(0);
        Handler files = StaticFileHandler.of(root);

        assertEquals(
                404,
                files.handle(new GetRequest("/absent.txt", OpenFiles.of(none)))
                        .status()
                        .code());
    }

    @Test
    void aNotModifiedAnswerGivesItsFileBackAtOnce() throws Exception {
        var permits = new Semaphore(1);
        Handler files = StaticFileHandler.of(root);
        Response first = files.handle(new GetRequest("/a.txt", OpenFiles.of(permits)));
        String modified = first.headers().first("Last-Modified").orElseThrow();
        first.body().release();

        Response answer =
                files.handle(new GetRequest("/a.txt", OpenFiles.of(permits)).header("If-Modified-Since", modified));

        assertEquals(304, answer.status().code());
        assertEquals(1, permits.availablePermits(), "a 304 sends no body: its file is closed by the handler");
    }

    @Test
    void aFileReadIntoTheCacheIsGivenBackAtOnce() throws Exception {
        var permits = new Semaphore(1);
        Handler files =
                StaticFileHandler.builder().addPath(root).cacheInMemory(true).build();

        Response response = files.handle(new GetRequest("/a.txt", OpenFiles.of(permits)));

        assertEquals(200, response.status().code());
        assertEquals(1, permits.availablePermits(), "the answer comes from memory");
        assertEquals(INSIDE, text(response));
    }

    @Test
    void aSidecarTagReadsTheDescriptorAndTheFileIsGivenBackWithItsBody() throws Exception {
        var permits = new Semaphore(1);
        Files.writeString(root.resolve("a.txt.gz"), "gz inside");
        Handler files = StaticFileHandler.builder()
                .addPath(root)
                .preferPrecompressed(true)
                .build();
        Request request = new GetRequest("/a.txt", OpenFiles.of(permits)).accepting("gzip");

        Response response = files.handle(request);

        assertTrue(response.headers().first("ETag").isPresent(), "tagged by a hash of the bytes");
        assertEquals(0, permits.availablePermits());
        response.body().release();
        assertEquals(1, permits.availablePermits());
    }

    @Test
    void aResponseNoOneWritesIsNotCountedOnceItsBodyIsReleasedEvenForAHead() throws Exception {
        var permits = new Semaphore(1);
        Handler files = StaticFileHandler.of(root);

        Response head = files.handle(new GetRequest("/a.txt", OpenFiles.of(permits)).method(HttpMethod.HEAD));
        assertEquals(200, head.status().code());
        head.body().release();

        assertEquals(1, permits.availablePermits());
    }

    @Test
    void theBodyOfAnOpenFileReadsItsRangeByPosition() throws Exception {
        Handler files = StaticFileHandler.of(root);
        Response response = files.handle(new GetRequest("/a.txt", OpenFiles.unlimited()));
        Body body = response.body();

        assertEquals(INSIDE.length(), body.contentLength());
        try (InputStream in = body.asInputStream()) {
            assertEquals('i', in.read());
            assertEquals("nside", new String(in.readNBytes(5), StandardCharsets.UTF_8));
            assertTrue(in.available() > 0);
        }
    }

    @Test
    void aFileIsGivenBackWhenTheAnswerFailsBeforeItsBody() {
        var permits = new Semaphore(1);
        Handler files = StaticFileHandler.of(root);
        Request request = new GetRequest("/a.txt", OpenFiles.of(permits)).failingAtHeaders(1);

        assertThrows(IllegalStateException.class, () -> files.handle(request));

        assertEquals(1, permits.availablePermits());
    }

    @Test
    void aSidecarIsGivenBackWhenTheAnswerFailsBeforeItsBody() throws Exception {
        var permits = new Semaphore(1);
        Files.writeString(root.resolve("a.txt.gz"), "gz inside");
        Handler files = StaticFileHandler.builder()
                .addPath(root)
                .preferPrecompressed(true)
                .build();
        // the first read of the headers is the Accept-Encoding of the lookup, the second the validators of the answer
        Request request = new GetRequest("/a.txt", OpenFiles.of(permits))
                .accepting("gzip")
                .failingAtHeaders(2);

        assertThrows(IllegalStateException.class, () -> files.handle(request));

        assertEquals(1, permits.availablePermits());
    }

    @Test
    void anUnreadableFileIsNotFoundAndHoldsNoPlace() throws Exception {
        Path locked = Files.writeString(root.resolve("locked.txt"), "x");
        assumeTrue(
                locked.getFileSystem().supportedFileAttributeViews().contains("posix"), "POSIX permissions are needed");
        Files.setPosixFilePermissions(locked, java.util.Set.of());
        assumeTrue(!Files.isReadable(locked), "the tests do not run as a user that reads everything");
        var permits = new Semaphore(1);

        Response response = StaticFileHandler.of(root).handle(new GetRequest("/locked.txt", OpenFiles.of(permits)));

        assertEquals(404, response.status().code());
        assertEquals(1, permits.availablePermits());
    }

    private static boolean canLink() {
        try {
            Path dir = Files.createTempDirectory("probe");
            try {
                Files.createSymbolicLink(dir.resolve("l"), dir);
                return true;
            } finally {
                Files.deleteIfExists(dir.resolve("l"));
                Files.delete(dir);
            }
        } catch (IOException | UnsupportedOperationException _) {
            return false;
        }
    }

    private static void replaceByLinkTo(Path file, Path target) throws IOException {
        Files.delete(file);
        Files.createSymbolicLink(file, target);
    }

    private static String text(Response response) throws IOException {
        try (InputStream in = response.body().asInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** A request of a path, with the places it takes its files from. */
    private record GetRequest(
            String path,
            OpenFiles openFiles,
            HttpMethod method,
            Map<String, String> fields,
            int failingCall,
            AtomicInteger calls)
            implements Request {

        GetRequest(String path, OpenFiles openFiles) {
            this(path, openFiles, HttpMethod.GET, Map.of(), 0, new AtomicInteger());
        }

        GetRequest method(HttpMethod other) {
            return new GetRequest(path, openFiles, other, fields, failingCall, calls);
        }

        /** A request whose {@code headers()} fails at its {@code call}th call. */
        GetRequest failingAtHeaders(int call) {
            return new GetRequest(path, openFiles, method, fields, call, calls);
        }

        GetRequest accepting(String coding) {
            return header("Accept-Encoding", coding);
        }

        GetRequest header(String name, String value) {
            var more = new java.util.HashMap<>(fields);
            more.put(name, value);
            return new GetRequest(path, openFiles, method, Map.copyOf(more), failingCall, calls);
        }

        @Override
        public URI uri() {
            return URI.create("http://localhost" + path);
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
            if (failingCall > 0 && calls.incrementAndGet() == failingCall) throw new IllegalStateException("failed");
            var builder = Headers.builder();
            fields.forEach(builder::add);
            return builder.build();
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
