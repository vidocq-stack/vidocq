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
package io.vidocq.transport.chappe.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

import org.junit.jupiter.api.Test;

/** {@link Filter#gzip()} compresses as the body is sent, never the whole body ahead of it (BUG-20261210-4). */
class GzipBodyTest {

    private static final byte[] TEXT =
            "a compressible line of text, again and again\n".repeat(50_000).getBytes(StandardCharsets.US_ASCII);

    @Test
    void theFilterDoesNotReadTheBodyBeforeTheServerSendsIt() throws Exception {
        var sending = new AtomicBoolean();
        var body = Body.of(new GuardedStream(new java.io.ByteArrayInputStream(TEXT), sending), -1);

        Response response = Filter.gzip().apply(_ -> text(body)).handle(acceptingGzip());

        assertEquals("gzip", response.headers().firstOrNull("Content-Encoding"));
        assertEquals("Accept-Encoding", response.headers().firstOrNull("Vary"));
        assertFalse(response.headers().contains("Content-Length"));
        assertEquals(-1, response.body().contentLength());
        sending.set(true);
        assertArrayEquals(TEXT, gunzip(response.body().asInputStream()));
    }

    /** A stream beyond what the process may hold waits, holding nothing, for one to close (BUG-20270101-107). */
    @Test
    void aStreamPastTheDeflatersTheProcessMayHoldWaitsForOneToClose() throws Exception {
        var permits = new java.util.concurrent.Semaphore(2);
        var body = new GzipBody(Body.of(TEXT), permits);
        InputStream first = body.asInputStream();
        InputStream second = body.asInputStream();
        assertEquals(0, permits.availablePermits());

        var third = new java.util.concurrent.CompletableFuture<InputStream>();
        Thread.ofVirtual().start(() -> third.complete(body.asInputStream()));
        Thread.sleep(200); // NOSONAR java:S2925 - gives the third stream time to wait
        assertFalse(third.isDone(), "the third stream waits for a deflater");

        first.close();
        first.close(); // closed once: no second permit
        InputStream opened = third.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(0, permits.availablePermits());
        second.close();
        opened.close();
        assertEquals(2, permits.availablePermits());
    }

    @Test
    void aStreamInterruptedWhileWaitingForADeflaterFailsAndKeepsTheInterrupt() {
        var permits = new java.util.concurrent.Semaphore(0);
        var body = new GzipBody(Body.of(TEXT), permits);

        Thread.currentThread().interrupt();
        try {
            var failure = assertThrows(java.io.UncheckedIOException.class, body::asInputStream);
            assertTrue(failure.getCause() instanceof java.io.InterruptedIOException);
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept for the caller");
        } finally {
            Thread.interrupted(); // clears the flag for the tests that follow
        }
        assertEquals(0, permits.availablePermits());
    }

    @Test
    void aSourceThatCannotBeOpenedGivesItsDeflaterBack() {
        var permits = new java.util.concurrent.Semaphore(1);
        var unopenable = new Body() {
            @Override
            public long contentLength() {
                return -1;
            }

            @Override
            public InputStream asInputStream() {
                throw new IllegalStateException("cannot open");
            }

            @Override
            public Flow.Publisher<ByteBuffer> asPublisher() {
                throw new UnsupportedOperationException();
            }
        };

        var body = new GzipBody(unopenable, permits);
        var failure = assertThrows(IllegalStateException.class, body::asInputStream);

        assertEquals("cannot open", failure.getMessage());
        assertEquals(1, permits.availablePermits(), "the permit is back: no stream will close to give it");
    }

    @Test
    void aStreamOfASourceAloneCompressesWithoutAPermit() throws Exception {
        try (var in = new GzipBody.GzipInputStream(new java.io.ByteArrayInputStream(TEXT))) {
            assertArrayEquals(TEXT, gunzip(in));
        }
    }

    @Test
    void theDeflatersOfTheProcessAreGivenBackWhenItsStreamsClose() throws Exception {
        int before = GzipBody.availableDeflaters();
        try (var in = new GzipBody(Body.of(TEXT)).asInputStream()) {
            assertEquals(before - 1, GzipBody.availableDeflaters());
            assertTrue(in.read() >= 0);
        }
        assertEquals(before, GzipBody.availableDeflaters());
    }

    @Test
    void anEndlessBodyIsCompressedAsItIsRead() throws Exception {
        var endless = new InputStream() {
            @Override
            public int read() {
                return 'a';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                java.util.Arrays.fill(b, off, off + len, (byte) 'a');
                return len;
            }
        };
        Response response = Filter.gzip().apply(_ -> text(Body.of(endless))).handle(acceptingGzip());

        try (var in = new GZIPInputStream(response.body().asInputStream())) {
            byte[] first = in.readNBytes(8 * 1024 * 1024);
            assertEquals(8 * 1024 * 1024, first.length);
        }
    }

    @Test
    void whatTheSourceHoldsNowIsFlushedBeforeTheNextRead() throws Exception {
        byte[] event = "data: first\n\n".getBytes(StandardCharsets.US_ASCII);
        var source = new InputStream() {
            private boolean served;

            @Override
            public int read() {
                throw new AssertionError("single-byte read");
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (served) throw new AssertionError("read again before the first bytes were sent");
                served = true;
                System.arraycopy(event, 0, b, off, event.length);
                return event.length;
            }
        };
        var gzip = new GzipBody(Body.of(source)).asInputStream();

        byte[] header = gzip.readNBytes(10);
        assertEquals(0x1f, header[0] & 0xff);
        assertEquals(0x8b, header[1] & 0xff);
        var deflated = new byte[1024];
        int n = gzip.read(deflated);

        assertArrayEquals(event, inflate(deflated, n));
    }

    @Test
    void anEmptyBodyGivesAnEmptyGzipMember() throws Exception {
        assertArrayEquals(new byte[0], gunzip(new GzipBody(Body.of(InputStream.nullInputStream())).asInputStream()));
    }

    @Test
    void singleByteReadsGiveTheSameStream() throws Exception {
        byte[] small = "hello, hello, hello".getBytes(StandardCharsets.US_ASCII);
        var in = new GzipBody(Body.of(small)).asInputStream();
        var out = new ByteArrayOutputStream();
        for (int b = in.read(); b >= 0; b = in.read()) out.write(b);

        assertArrayEquals(small, gunzip(new java.io.ByteArrayInputStream(out.toByteArray())));
        assertEquals(0, in.read(new byte[0], 0, 0));
    }

    @Test
    void releasingTheCompressedBodyReleasesTheSource() throws Exception {
        var released = new AtomicInteger();
        var source = new CountingBody(released);
        var gzip = new GzipBody(source);
        var in = gzip.asInputStream();

        gzip.release();
        gzip.release();
        in.close();

        assertEquals(1, released.get());
        assertThrows(IOException.class, in::read, "a read after the release fails");
    }

    @Test
    void thePublisherDeliversTheCompressedBytes() throws Exception {
        var publisher = new GzipBody(Body.of("hello".getBytes(StandardCharsets.US_ASCII))).asPublisher();
        var out = new ByteArrayOutputStream();
        var done = new java.util.concurrent.CompletableFuture<Void>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                var bytes = new byte[item.remaining()];
                item.get(bytes);
                out.writeBytes(bytes);
            }

            @Override
            public void onError(Throwable t) {
                done.completeExceptionally(t);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });
        done.get(10, java.util.concurrent.TimeUnit.SECONDS);

        assertEquals(
                "hello",
                new String(gunzip(new java.io.ByteArrayInputStream(out.toByteArray())), StandardCharsets.UTF_8));
    }

    @Test
    void aSmallBodyOfKnownLengthIsNotCompressed() throws Exception {
        Response response = Filter.gzip().apply(_ -> text(Body.of("short"))).handle(acceptingGzip());

        assertFalse(response.headers().contains("Content-Encoding"));
        assertTrue(response.body().contentLength() > 0);
    }

    /**
     * HTTP/1.0 has no chunked encoding: on a connection the client keeps alive, a body without a length cannot be
     * delimited, so the response keeps its own body and length.
     */
    @Test
    void anHttp10RequestThatKeepsItsConnectionIsNotCompressed() throws Exception {
        var request = new GzipRequest(
                HttpVersion.HTTP_1_0,
                Headers.builder()
                        .add("Accept-Encoding", "gzip")
                        .add("Connection", "Keep-Alive")
                        .build());
        String big = "hello world ".repeat(400);

        Response response = Filter.gzip().apply(_ -> text(Body.of(big))).handle(request);

        assertFalse(response.headers().contains("Content-Encoding"));
        assertEquals(big.length(), response.body().contentLength());
    }

    /** An HTTP/1.0 response without keep-alive ends with its connection: a compressed body needs no length. */
    @Test
    void anHttp10RequestThatClosesItsConnectionIsCompressed() throws Exception {
        var request = new GzipRequest(HttpVersion.HTTP_1_0, Headers.of("Accept-Encoding", "gzip"));
        String big = "hello world ".repeat(400);

        Response response = Filter.gzip().apply(_ -> text(Body.of(big))).handle(request);

        assertEquals("gzip", response.headers().firstOrNull("Content-Encoding"));
        assertEquals(big, new String(gunzip(response.body().asInputStream()), StandardCharsets.UTF_8));
    }

    /**
     * A strong ETag names the bytes of the uncompressed body: the compressed answer carries it weak, so a cache cannot
     * take one for the other (BUG-20261210-71). A weak one is kept as it is.
     */
    @Test
    void aStrongETagOfACompressedAnswerIsMadeWeak() throws Exception {
        String big = "hello world ".repeat(400);

        Response strong =
                Filter.gzip().apply(_ -> withHeader(big, "ETag", "\"abc\"")).handle(acceptingGzip());
        Response weak =
                Filter.gzip().apply(_ -> withHeader(big, "ETag", "W/\"abc\"")).handle(acceptingGzip());

        assertEquals("gzip", strong.headers().firstOrNull("Content-Encoding"));
        assertEquals(java.util.List.of("W/\"abc\""), strong.headers().all("ETag"));
        assertEquals(java.util.List.of("W/\"abc\""), weak.headers().all("ETag"));
    }

    /** {@code Vary: Accept-Encoding} once, whatever the response already said (BUG-20261210-71). */
    @Test
    void varyNamesAcceptEncodingOnce() throws Exception {
        String big = "hello world ".repeat(400);

        Response named = Filter.gzip()
                .apply(_ -> withHeader(big, "Vary", "Origin, accept-encoding"))
                .handle(acceptingGzip());
        Response star = Filter.gzip().apply(_ -> withHeader(big, "Vary", "*")).handle(acceptingGzip());
        Response other =
                Filter.gzip().apply(_ -> withHeader(big, "Vary", "Origin")).handle(acceptingGzip());

        assertEquals(
                java.util.List.of("Origin, accept-encoding"), named.headers().all("Vary"));
        assertEquals(java.util.List.of("*"), star.headers().all("Vary"));
        assertEquals(
                java.util.List.of("Origin", "Accept-Encoding"), other.headers().all("Vary"));
    }

    private static Response withHeader(String body, String name, String value) {
        return Response.builder()
                .status(StatusCode.OK)
                .header("Content-Type", "text/plain")
                .header(name, value)
                .body(Body.of(body))
                .build();
    }

    private static Response text(Body body) {
        return Response.builder()
                .status(StatusCode.OK)
                .header("Content-Type", "text/plain")
                .body(body)
                .build();
    }

    private static byte[] gunzip(InputStream compressed) throws IOException {
        try (var in = new GZIPInputStream(compressed)) {
            return in.readAllBytes();
        }
    }

    private static byte[] inflate(byte[] deflated, int length) throws DataFormatException {
        try (var inflater = new Inflater(true)) {
            inflater.setInput(deflated, 0, length);
            var out = new byte[1024];
            int n = inflater.inflate(out);
            return java.util.Arrays.copyOf(out, n);
        }
    }

    private static Request acceptingGzip() {
        return new GzipRequest();
    }

    /** Fails a read until {@code sending} is set: the server sends the body after the filter returned. */
    private static final class GuardedStream extends java.io.FilterInputStream {
        private final AtomicBoolean sending;

        GuardedStream(InputStream in, AtomicBoolean sending) {
            super(in);
            this.sending = sending;
        }

        @Override
        public int read() throws IOException {
            check();
            return super.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            check();
            return super.read(b, off, len);
        }

        private void check() {
            if (!sending.get()) throw new AssertionError("the body was read before the server sends it");
        }
    }

    /** A body that counts its releases. */
    private record CountingBody(AtomicInteger released) implements Body {
        @Override
        public long contentLength() {
            return -1;
        }

        @Override
        public InputStream asInputStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public Flow.Publisher<ByteBuffer> asPublisher() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void release() {
            released.incrementAndGet();
        }
    }

    /** A {@code GET /} that accepts gzip. */
    private record GzipRequest(HttpVersion version, Headers headers) implements Request {
        GzipRequest() {
            this(HttpVersion.HTTP_1_1, Headers.of("Accept-Encoding", "gzip"));
        }

        @Override
        public HttpMethod method() {
            return HttpMethod.GET;
        }

        @Override
        public URI uri() {
            return URI.create("http://localhost/");
        }

        @Override
        public String path() {
            return "/";
        }

        @Override
        public String query() {
            return null;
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
