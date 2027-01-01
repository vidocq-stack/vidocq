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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * BUG-20261204-05: the HTTP/1.1 reads of a request body that bring the handler no data are bounded as a whole.
 *
 * <ul>
 *   <li>The drain of a body the handler left unread was bounded per read only, by {@code readTimeout}, and by
 *       {@code maxDrainSize} bytes: a client could send its body one byte just under the timeout, up to 1 MiB, and
 *       keep the connection and its thread with no handler involved. The drain is now bounded as a whole by
 *       {@code readTimeout}, from its start; past it the connection closes instead of serving a next request.</li>
 *   <li>While a handler reads a chunked body, each framing element (the line end after a chunk's data, a chunk-size
 *       line with its extensions, the trailer section) was bounded per read only: up to 8 KiB of one size line, and
 *       {@code maxRequestSize} bytes of trailers, could be dripped with no data reaching the handler. Each element
 *       must now arrive whole within {@code readTimeout}. The data of a chunk keeps its bound on each read: a slow
 *       upload that progresses is not cut.</li>
 * </ul>
 *
 * <p>Each assertion waits for the server's close with a client {@code SO_TIMEOUT} well above the bound under test,
 * so a close seen before it is the server's, not the client's.
 */
class Http1BodyWaitBoundsTest {

    private static final Duration READ_TIMEOUT = Duration.ofMillis(500);

    /** The pace of a drip: well under {@link #READ_TIMEOUT}, so a bound on each read never fires. */
    private static final Duration DRIP = Duration.ofMillis(100);

    private static final int CLIENT_TIMEOUT_MS = 5_000;

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    private Server server;

    @BeforeAll
    static void contexts() throws Exception {
        KeyStore serverKeys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        KeyStore trustServer = TlsFixtures.trustStore(TlsFixtures.certificate(serverKeys, "server"));
        serverContext = TlsFixtures.context(serverKeys, trustServer);
        clientContext = TlsFixtures.context(null, trustServer);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop();
    }

    private int start(Handler handler, boolean tls) {
        var builder = Server.builder()
                .host("127.0.0.1")
                .port(0)
                .readTimeout(READ_TIMEOUT)
                .idleTimeout(Duration.ofSeconds(30))
                .writeTimeout(Duration.ofSeconds(5))
                .handler(handler);
        if (tls) builder.tls(serverContext, ClientAuth.NONE);
        server = builder.build();
        server.start();
        return server.port();
    }

    // --- The drain of an unread body ---------------------------------------------------------

    /**
     * The repro: the handler answers without reading, and the client drips its body one byte every 100 ms. Bounded
     * per read, the drain went on for the whole body and kept the connection; it is now cut at its deadline.
     */
    @Test
    void anUnreadBodyDrippedAfterTheResponseIsCutAtTheReadTimeout() throws IOException {
        assertUnreadBodyDripCut(false, "Content-Length: 1000\r\n", "x".repeat(1000));
    }

    @Test
    void anUnreadTlsBodyDrippedAfterTheResponseIsCutAtTheReadTimeout() throws IOException {
        assertUnreadBodyDripCut(true, "Content-Length: 1000\r\n", "x".repeat(1000));
    }

    /** A chunked body left unread, dripped as one long chunk extension, is cut the same way. */
    @Test
    void anUnreadChunkedBodyDrippedAsFramingIsCutAtTheReadTimeout() throws IOException {
        assertUnreadBodyDripCut(false, "Transfer-Encoding: chunked\r\n", "1;" + "a".repeat(1000));
    }

    @Test
    void anUnreadTlsChunkedBodyDrippedAsFramingIsCutAtTheReadTimeout() throws IOException {
        assertUnreadBodyDripCut(true, "Transfer-Encoding: chunked\r\n", "1;" + "a".repeat(1000));
    }

    /**
     * A slow upload that keeps progressing (about 80 KB/s), left unread and longer than the drain's time: the drain
     * stops at its deadline between two reads, and the connection ends with a lingering close. The client sees the
     * response, then a clean end of stream, and may keep sending for a while: the server still reads and discards.
     * Cut by the watchdog in the middle of a read, the connection was closed at once, and the client's next writes
     * failed.
     */
    @Test
    void aSlowUnreadUploadEndsWithALingeringClose() throws IOException {
        int port = start(_ -> Response.ok("pong"), false);
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(CLIENT_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            send(out, "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 400000\r\n\r\n");
            assertTrue(readOneResponse(in).startsWith("HTTP/1.1 200"), "the handler answers without reading");
            var writeFailedAt = new AtomicLong();
            var done = new AtomicBoolean();
            Thread feeder =
                    Thread.ofVirtual().name("steady-upload-feeder").start(() -> steadyUpload(out, writeFailedAt, done));
            try {
                assertEquals(-1, in.read(), "a clean end of stream after the response, no reset");
                long endOfStream = System.nanoTime();
                letTimePass(Duration.ofMillis(400));
                long failedAt = writeFailedAt.get();
                assertTrue(
                        failedAt == 0
                                || failedAt - endOfStream
                                        > Duration.ofMillis(300).toNanos(),
                        "the server still reads what the client sends after its end of stream");
            } finally {
                done.set(true);
                feeder.interrupt();
                joinFeeder(feeder);
            }
        }
    }

    /** A body left unread that arrives in parts within the bound is drained, and the connection serves on. */
    @Test
    void anUnreadBodyThatArrivesWithinTheReadTimeoutIsDrainedForKeepAlive() throws IOException {
        int port = start(_ -> Response.ok("pong"), false);
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(CLIENT_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            send(out, "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n\r\nxxxxx");
            assertTrue(readOneResponse(in).startsWith("HTTP/1.1 200"), "the response to the first request");
            letTimePass(DRIP);
            send(out, "xxxxx");
            send(out, "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n");
            assertTrue(readOneResponse(in).startsWith("HTTP/1.1 200"), "the next request on the connection");
        }
    }

    // --- Chunked framing while the handler reads ------------------------------------------------

    /** One chunk-size line, dripped as a long extension: no data reaches the handler, whose read is cut. */
    @Test
    void aChunkSizeLineDrippedWhileTheHandlerReadsIsCut() throws Exception {
        assertFramingDripCut(false, "", "1;" + "a".repeat(1000));
    }

    @Test
    void aTlsChunkSizeLineDrippedWhileTheHandlerReadsIsCut() throws Exception {
        assertFramingDripCut(true, "", "1;" + "a".repeat(1000));
    }

    /**
     * The line end after a chunk's data used to take a run of carriage returns, which a client could drip to hold the
     * handler's read until the framing bound cut it. It is CRLF and nothing else now (BUG-20261205-85): the second
     * carriage return fails the read at once, and the connection closes.
     */
    @Test
    void carriageReturnsAfterChunkDataFailTheReadAtOnce() throws Exception {
        var failure = new CompletableFuture<Throwable>();
        int port = start(readingTheBody(failure), false);
        try (var socket = open(port, false)) {
            long start = System.nanoTime();
            send(
                    socket.getOutputStream(),
                    "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n1\r\nx\r\r\r");
            Throwable thrown = handlerFailure(failure);
            assertInstanceOf(IOException.class, thrown, "the handler's read fails");
            assertFalse(thrown instanceof SocketTimeoutException, "failed by the framing, not by the bound");
            assertEquals("Chunk data not followed by CRLF", thrown.getMessage());
            assertServerClosed(socket.getInputStream(), start, 0, false);
        }
    }

    /** The trailer section, dripped after the last chunk: the handler's read is cut too. */
    @Test
    void aTrailerSectionDrippedWhileTheHandlerReadsIsCut() throws Exception {
        assertFramingDripCut(false, "1\r\nx\r\n0\r\n", "X-Trailer: " + "a".repeat(1000));
    }

    @Test
    void aTlsTrailerSectionDrippedWhileTheHandlerReadsIsCut() throws Exception {
        assertFramingDripCut(true, "1\r\nx\r\n0\r\n", "X-Trailer: " + "a".repeat(1000));
    }

    // --- Slow uploads the handler reads are not cut ------------------------------------------------

    /**
     * Chunks of 1 KiB sent one every 100 ms, past the read timeout in all, each line whole: the handler reads them all.
     * Each 1 KiB that arrives gives the body's reads the whole timeout again.
     */
    @Test
    void aSlowChunkedUploadThatTheHandlerReadsIsServed() throws IOException {
        assertSlowUploadServed(false, "Transfer-Encoding: chunked\r\n", 12, KIB_CHUNK, "0\r\n\r\n", 1_024);
    }

    @Test
    void aSlowTlsChunkedUploadThatTheHandlerReadsIsServed() throws IOException {
        assertSlowUploadServed(true, "Transfer-Encoding: chunked\r\n", 12, KIB_CHUNK, "0\r\n\r\n", 1_024);
    }

    /** A body dripped 1 KiB every 100 ms, past the read timeout in all: the handler reads it all. */
    @Test
    void aSlowFixedLengthUploadThatTheHandlerReadsIsServed() throws IOException {
        assertSlowUploadServed(false, "Content-Length: 12288\r\n", 12, "x".repeat(1_024), "", 1_024);
    }

    /** The same body dripped a byte at a time: each wait is short, but together they pass the timeout: it is cut. */
    @Test
    void aFixedLengthUploadDrippedAByteAtATimeIsCut() throws Exception {
        int port = start(Http1BodyWaitBoundsTest::echoLength, false);
        try (var socket = open(port, false)) {
            OutputStream out = socket.getOutputStream();
            long start = System.nanoTime();
            send(out, "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 64\r\n\r\n");
            var feeder = new AtomicBoolean();
            var thread = Thread.ofVirtual().start(() -> {
                try {
                    for (int i = 0; i < 64 && !feeder.get(); i++) {
                        letTimePass(DRIP);
                        send(out, "x");
                    }
                } catch (IOException _) {
                    // the server closed the connection: what this test expects
                }
            });
            String response;
            try {
                response = readOneResponse(socket.getInputStream());
            } catch (IOException _) {
                response = ""; // the connection was closed without a response
            }
            feeder.set(true);
            thread.join();
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMs < 4_000, "cut at the read timeout, not served after 64 drips: " + elapsedMs + " ms");
            assertFalse(response.endsWith("\r\n\r\n64"), response);
        }
    }

    private static final String KIB_CHUNK = "400\r\n" + "x".repeat(1_024) + "\r\n";

    /** A chunk whose size line arrives in parts within the bound, and trailers after the last chunk, are read. */
    @Test
    void aChunkedUploadWhoseLinesArriveInPartsWithinTheBoundIsServed() throws IOException {
        int port = start(Http1BodyWaitBoundsTest::echoLength, false);
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(CLIENT_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            send(out, "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n3");
            letTimePass(DRIP);
            send(out, ";ext=1\r\nabc\r\n0\r\nX-Trai");
            letTimePass(DRIP);
            send(out, "ler: t\r\n\r\n");
            String response = readOneResponse(socket.getInputStream());
            assertTrue(response.startsWith("HTTP/1.1 200"), response);
            assertTrue(response.endsWith("\r\n\r\n3"), response);
        }
    }

    // -------------------------------------------------------------------------------------------

    /**
     * The handler answers at once without reading; the client sends a head with {@code framing}, then drips {@code
     * body}. The response comes, then the server's close, at the drain's deadline, before the body is all sent.
     */
    private void assertUnreadBodyDripCut(boolean tls, String framing, String body) throws IOException {
        int port = start(_ -> Response.ok("pong"), tls);
        try (var socket = open(port, tls)) {
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            send(out, "POST / HTTP/1.1\r\nHost: localhost\r\n" + framing + "\r\n");
            assertTrue(readOneResponse(in).startsWith("HTTP/1.1 200"), "the handler answers without reading");
            long start = System.nanoTime();
            withDripFeeder(out, body.getBytes(StandardCharsets.US_ASCII), sent -> {
                assertServerClosed(in, start, READ_TIMEOUT.toMillis() - 200, true);
                assertTrue(sent.get() < body.length(), "cut before the whole body was sent (" + sent.get() + ")");
            });
        }
    }

    /**
     * The handler reads its chunked body; the client sends a head and {@code prefix}, then drips {@code framing}. The
     * handler's read fails with {@link SocketTimeoutException} at the element's deadline, and the server closes the
     * connection, with or without a response.
     */
    private void assertFramingDripCut(boolean tls, String prefix, String framing) throws Exception {
        var failure = new CompletableFuture<Throwable>();
        int port = start(readingTheBody(failure), tls);
        try (var socket = open(port, tls)) {
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            send(out, "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n" + prefix);
            long start = System.nanoTime();
            withDripFeeder(out, framing.getBytes(StandardCharsets.US_ASCII), sent -> {
                Throwable thrown = handlerFailure(failure);
                long elapsedMs = (System.nanoTime() - start) / 1_000_000;
                assertInstanceOf(SocketTimeoutException.class, thrown, "the handler's read is cut by the bound");
                assertTrue(elapsedMs >= READ_TIMEOUT.toMillis() - 100, "cut by the bound (" + elapsedMs + " ms)");
                assertServerClosed(in, start, 0, false);
                assertTrue(sent.get() < framing.length(), "cut before the framing was all sent (" + sent.get() + ")");
            });
        }
    }

    /** A handler that reads its body to the end, and completes {@code failure} with what its read threw, or null. */
    private static Handler readingTheBody(CompletableFuture<Throwable> failure) {
        return req -> {
            try {
                req.body().asInputStream().readAllBytes();
                failure.complete(null);
            } catch (IOException e) {
                failure.complete(e);
                throw new UncheckedIOException(e);
            }
            return Response.ok("read");
        };
    }

    /**
     * The handler reads its body and answers its length; the client sends a head with {@code framing}, then {@code
     * count} times {@code piece}, one every 100 ms, then {@code end}. The whole upload takes longer than the read
     * timeout, and is served.
     */
    private void assertSlowUploadServed(
            boolean tls, String framing, int count, String piece, String end, int bytesPerPiece) throws IOException {
        int port = start(Http1BodyWaitBoundsTest::echoLength, tls);
        try (var socket = open(port, tls)) {
            OutputStream out = socket.getOutputStream();
            long start = System.nanoTime();
            send(out, "POST / HTTP/1.1\r\nHost: localhost\r\n" + framing + "\r\n");
            for (int i = 0; i < count; i++) {
                letTimePass(DRIP);
                send(out, piece);
            }
            send(out, end);
            String response = readOneResponse(socket.getInputStream());
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMs > READ_TIMEOUT.toMillis(), "the upload outlasts the read timeout");
            assertTrue(response.startsWith("HTTP/1.1 200"), response);
            assertTrue(response.endsWith("\r\n\r\n" + count * bytesPerPiece), response);
        }
    }

    private static Response echoLength(Request req) {
        try {
            return Response.ok(String.valueOf(req.body().asInputStream().readAllBytes().length));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Throwable handlerFailure(CompletableFuture<Throwable> failure)
            throws InterruptedException, ExecutionException {
        try {
            return failure.get(CLIENT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            return fail("the handler's read was not cut");
        }
    }

    private static Socket open(int port, boolean tls) throws IOException {
        Socket socket = tls
                ? clientContext.getSocketFactory().createSocket("127.0.0.1", port)
                : new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setSoTimeout(CLIENT_TIMEOUT_MS);
        if (socket instanceof SSLSocket ssl) ssl.startHandshake();
        return socket;
    }

    /** What runs while the drip feeder sends; {@code sent} counts the bytes it sent. */
    private interface WhileDripping {
        void run(AtomicInteger sent) throws Exception;
    }

    /** Runs {@code body} while a virtual thread writes {@code bytes} to {@code out}, one every {@link #DRIP}. */
    private static void withDripFeeder(OutputStream out, byte[] bytes, WhileDripping body) {
        var sent = new AtomicInteger();
        var done = new AtomicBoolean();
        Thread feeder = Thread.ofVirtual().name("body-drip-feeder").start(() -> dripFeed(out, bytes, sent, done));
        try {
            body.run(sent);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            done.set(true);
            feeder.interrupt();
            joinFeeder(feeder);
        }
    }

    private static void joinFeeder(Thread feeder) {
        try {
            assertTrue(feeder.join(Duration.ofSeconds(5)), "the feeder must stop");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Writes 1 KiB every 12 ms (about 80 KB/s) until the test ends; at the first failed write, records when it failed
     * in {@code writeFailedAt} and stops.
     */
    private static void steadyUpload(OutputStream out, AtomicLong writeFailedAt, AtomicBoolean done) {
        byte[] piece = new byte[1024];
        try {
            while (!done.get()) {
                out.write(piece);
                out.flush();
                letTimePass(Duration.ofMillis(12));
            }
        } catch (IOException _) {
            writeFailedAt.set(System.nanoTime());
        }
    }

    /**
     * Waits for the server's close, at least {@code minMs} after {@code start} and before the client's {@code
     * SO_TIMEOUT}. With {@code nothingMore}, no byte may come before it.
     */
    private static void assertServerClosed(InputStream in, long start, long minMs, boolean nothingMore)
            throws IOException {
        var received = new StringBuilder();
        boolean closed = awaitServerClose(in, received);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(closed, "the server must close the connection");
        if (nothingMore) assertEquals("", received.toString(), "nothing more before the close");
        assertTrue(elapsedMs >= minMs, "closed by the bound, not earlier (" + elapsedMs + " ms)");
        assertTrue(elapsedMs < CLIENT_TIMEOUT_MS - 500, "closed by the server (" + elapsedMs + " ms)");
    }

    /**
     * Reads until the server's close: EOF, or a reset or TLS failure (a byte the client sent after the server's close
     * may make the stack answer with one). A client {@code SO_TIMEOUT} is a failure.
     */
    private static boolean awaitServerClose(InputStream in, StringBuilder received) throws IOException {
        try {
            int b;
            while ((b = in.read()) != -1) received.append((char) b);
            return true;
        } catch (SocketTimeoutException e) {
            throw e;
        } catch (IOException _) {
            return true;
        }
    }

    /** Writes {@code bytes} one every {@link #DRIP}, until they are all sent, the write fails or the test ends. */
    private static void dripFeed(OutputStream out, byte[] bytes, AtomicInteger sent, AtomicBoolean done) {
        try {
            for (byte b : bytes) {
                letTimePass(DRIP);
                if (done.get()) return;
                out.write(b);
                out.flush();
                sent.incrementAndGet();
            }
        } catch (IOException _) {
            // the server closed the connection
        }
    }

    /** Lets {@code duration} pass: the pause is the stimulus under test, there is nothing to wait on. */
    private static void letTimePass(Duration duration) {
        long deadline = System.nanoTime() + duration.toNanos();
        for (long left = duration.toNanos(); left > 0; left = deadline - System.nanoTime()) {
            if (Thread.currentThread().isInterrupted()) return;
            LockSupport.parkNanos(left);
        }
    }

    private static void send(OutputStream out, String data) throws IOException {
        out.write(data.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String readOneResponse(InputStream in) throws IOException {
        var sb = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            sb.append((char) b);
            int headerEnd = sb.indexOf("\r\n\r\n");
            if (headerEnd >= 0 && sb.length() - (headerEnd + 4) >= contentLength(sb.substring(0, headerEnd + 4))) {
                return sb.toString();
            }
        }
        return sb.toString();
    }

    private static int contentLength(String headers) {
        var clIdx = headers.toLowerCase(Locale.ROOT).indexOf("content-length: ");
        if (clIdx < 0) return 0;
        var clEnd = headers.indexOf("\r\n", clIdx);
        return Integer.parseInt(headers.substring(clIdx + 16, clEnd).trim());
    }
}
