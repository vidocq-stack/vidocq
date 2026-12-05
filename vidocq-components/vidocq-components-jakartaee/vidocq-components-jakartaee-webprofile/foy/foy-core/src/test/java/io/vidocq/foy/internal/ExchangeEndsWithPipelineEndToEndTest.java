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
package io.vidocq.foy.internal;

import io.vidocq.chappe.api.Server;
import io.vidocq.foy.internal.bridge.ChappeServletBridge;
import io.vidocq.foy.internal.container.VidocqServletContext;
import io.vidocq.foy.internal.dispatcher.FilterRegistry;
import io.vidocq.foy.internal.dispatcher.ServletDispatcher;
import io.vidocq.foy.internal.dispatcher.UrlPatternMatcher;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The exchange of a committed response ends with its pipeline, not before (BUG-20261205-87). A
 * response that carries no body on the wire (HEAD, 204, 304) once handed chappe an empty body at its
 * first commit: chappe ended the exchange while the servlet still ran, so on HTTP/1.1 the servlet read
 * the next request of the connection (another client's headers behind a proxy), on HTTP/2 the stream's
 * slot was freed, and the writes of the servlet never failed, even after a stream reset.
 */
@Timeout(60)
class ExchangeEndsWithPipelineEndToEndTest {

    /** How long a servlet waits for what must not happen while it still runs. */
    private static final long WINDOW_MILLIS = 500;

    private static final byte[] H2_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int TYPE_HEADERS = 0x1;
    private static final int TYPE_RST_STREAM = 0x3;
    private static final int TYPE_SETTINGS = 0x4;
    private static final int FLAG_END_STREAM = 0x1;
    private static final int FLAG_END_HEADERS = 0x4;
    private static final int FLAG_ACK = 0x1;

    private Server server;

    /** Counted down when the next request of the connection reaches its servlet. */
    private final CountDownLatch nextServed = new CountDownLatch(1);
    /** Counted down when the HTTP/2 client saw the end of the stream. */
    private final CountDownLatch streamEnded = new CountDownLatch(1);
    /** What the servlet saw once it had committed, and whether what it waited for happened. */
    private final CompletableFuture<String> seen = new CompletableFuture<>();

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    /**
     * HTTP/1.1: the next request on the connection waits for the end of the pipeline, which reads its
     * own request after the commit, never the next one.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "HEAD, /commit",
            "GET, /commit?status=204",
            "GET, /commit?status=304",
            "HEAD, /commit?async=true",
            "GET, /commit?status=204&async=true",
            "GET, /close",
            "GET, /close?async=true"
    })
    void http11TheNextRequestWaitsForThePipeline(String method, String target) throws Exception {
        int port = start(nextServed);
        try (var client = new RawClient(port)) {
            client.send(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\n\r\n"
                    + "GET /next HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer bob-token\r\n\r\n");
            assertTrue(client.readHead().startsWith("HTTP/1.1 "));
            String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
            assertEquals(method + " " + path + " null overtaken=false", seen.get(20, TimeUnit.SECONDS));
            client.readUntil("next-body");
        }
    }

    /** HTTP/2: the stream ends with the pipeline, so it holds its slot of the concurrent streams until then. */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "HEAD, /commit",
            "GET, /commit?status=204",
            "GET, /commit?status=304",
            "HEAD, /commit?async=true",
            "GET, /commit?status=304&async=true"
    })
    void http2TheStreamEndsWithThePipeline(String method, String target) throws Exception {
        int port = start(streamEnded);
        try (var socket = h2Socket(port)) {
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());
            sendPrefaceAndSettings(in, out);
            writeFrame(out, TYPE_HEADERS, FLAG_END_HEADERS | FLAG_END_STREAM, 1, requestHeaders(method, target));
            out.flush();
            awaitFrame(in, 1, FLAG_END_STREAM);
            streamEnded.countDown();
            String path = target.substring(0, target.indexOf('?') < 0 ? target.length() : target.indexOf('?'));
            assertEquals(method + " " + path + " null overtaken=false", seen.get(20, TimeUnit.SECONDS));
        }
    }

    /**
     * HTTP/2: a stream reset reaches the servlet that streams into a body the wire does not carry: its
     * next write fails, as it would on a GET, so a loop that writes until a write fails ends.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "HEAD, /stream",
            "GET, /stream?status=204",
            "HEAD, /stream?async=true",
            "GET, /stream?status=304&async=true"
    })
    void http2AResetFailsTheWritesOfABodilessResponse(String method, String target) throws Exception {
        int port = start(streamEnded);
        try (var socket = h2Socket(port)) {
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());
            sendPrefaceAndSettings(in, out);
            writeFrame(out, TYPE_HEADERS, FLAG_END_HEADERS | FLAG_END_STREAM, 1, requestHeaders(method, target));
            out.flush();
            awaitFrame(in, 1, 0); // the response head, sent at the servlet's flush
            writeFrame(out, TYPE_RST_STREAM, 0, 1, new byte[] {0, 0, 0, 0x8}); // CANCEL
            out.flush();
            assertEquals("write failed", seen.get(20, TimeUnit.SECONDS));
        }
    }

    // ---- the application ----

    /**
     * {@code /commit} commits (HEAD, or the {@code status} parameter) and then waits for {@code during},
     * which must not happen while it runs, and records its own request as it reads it then;
     * {@code /close} does the same after closing a committed GET body; {@code /stream} commits then writes until
     * a write fails; {@code /next} answers the next request of the connection.
     */
    private int start(CountDownLatch during) {
        HttpServlet commit = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) {
                run(req, () -> {
                    String status = req.getParameter("status");
                    if (status != null) resp.setStatus(Integer.parseInt(status));
                    resp.flushBuffer();
                    record(req, during);
                });
            }
        };
        HttpServlet close = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) {
                run(req, () -> {
                    resp.setContentType("text/plain");
                    var body = resp.getOutputStream();
                    body.write("closed".getBytes(StandardCharsets.US_ASCII));
                    body.flush(); // committed: the body is live, and the close ends it on the wire
                    body.close();
                    record(req, during);
                });
            }
        };
        HttpServlet stream = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) {
                run(req, () -> {
                    String status = req.getParameter("status");
                    if (status != null) resp.setStatus(Integer.parseInt(status));
                    resp.flushBuffer();
                    writeUntilFailure(resp);
                });
            }
        };
        HttpServlet next = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                nextServed.countDown();
                resp.setContentType("text/plain");
                resp.getWriter().write("next-body");
            }
        };
        var mappings = List.of(
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/commit"), commit, "commit"),
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/close"), close, "close"),
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/stream"), stream, "stream"),
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/next"), next, "next"));
        var bridge = new ChappeServletBridge(new ServletDispatcher(mappings),
                new FilterRegistry(List.of()), TestSecurity.permitAll(new VidocqServletContext("/")), null, "/");
        var r = TestServerLauncher.start(bridge);
        server = r.server;
        return r.port;
    }

    /** What a servlet does, on its request thread or ({@code async=true}) on a thread of its async cycle. */
    @FunctionalInterface
    private interface Work {
        void run() throws IOException, InterruptedException;
    }

    private void run(HttpServletRequest req, Work work) {
        if (!"true".equals(req.getParameter("async"))) {
            perform(work);
            return;
        }
        var async = req.startAsync();
        async.setTimeout(0);
        async.start(() -> {
            try {
                perform(work);
            } finally {
                async.complete();
            }
        });
    }

    private void perform(Work work) {
        try {
            work.run();
        } catch (IOException | RuntimeException e) {
            seen.complete("failed: " + e);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            seen.complete("interrupted");
        }
    }

    /** Waits for what must not happen while the pipeline runs, then reads the request. */
    private void record(HttpServletRequest req, CountDownLatch during) throws InterruptedException {
        boolean overtaken = during.await(WINDOW_MILLIS, TimeUnit.MILLISECONDS);
        seen.complete(req.getMethod() + " " + req.getRequestURI() + " " + req.getHeader("Authorization")
                + " overtaken=" + overtaken);
    }

    /** Writes until a write fails, for at most 20 seconds. */
    private void writeUntilFailure(HttpServletResponse resp) throws IOException {
        var body = resp.getOutputStream();
        byte[] chunk = new byte[1024];
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try {
            while (System.nanoTime() < deadline) {
                body.write(chunk);
                body.flush();
            }
        } catch (IOException _) {
            seen.complete("write failed");
            return;
        }
        seen.complete("no write failed");
    }

    // ---- HTTP/2 client (prior knowledge, as in chappe's own tests) ----

    private static Socket h2Socket(int port) throws IOException {
        var socket = new Socket();
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
        socket.setSoTimeout(20_000);
        return socket;
    }

    private static void sendPrefaceAndSettings(DataInputStream in, DataOutputStream out) throws IOException {
        out.write(H2_PREFACE);
        writeFrame(out, TYPE_SETTINGS, 0, 0, new byte[0]);
        out.flush();
        for (int i = 0; i < 2; i++) skipFrame(in); // server SETTINGS + ACK of ours
        writeFrame(out, TYPE_SETTINGS, FLAG_ACK, 0, new byte[0]);
        out.flush();
    }

    /** Reads frames up to the first one of {@code streamId} carrying every flag of {@code flags}. */
    private static void awaitFrame(DataInputStream in, int streamId, int flags) throws IOException {
        while (true) {
            int len = (in.readUnsignedByte() << 16) | (in.readUnsignedByte() << 8) | in.readUnsignedByte();
            in.readUnsignedByte(); // type
            int frameFlags = in.readUnsignedByte();
            int stream = in.readInt() & 0x7FFFFFFF;
            in.readNBytes(len);
            if (stream == streamId && (frameFlags & flags) == flags) return;
        }
    }

    private static void writeFrame(DataOutputStream out, int type, int flags, int streamId, byte[] payload)
            throws IOException {
        int len = payload.length;
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write(type & 0xFF);
        out.write(flags & 0xFF);
        out.writeInt(streamId & 0x7FFFFFFF);
        out.write(payload);
    }

    private static void skipFrame(DataInputStream in) throws IOException {
        int len = (in.readUnsignedByte() << 16) | (in.readUnsignedByte() << 8) | in.readUnsignedByte();
        in.readUnsignedByte(); // type
        in.readUnsignedByte(); // flags
        in.readInt(); // stream id
        in.readNBytes(len);
    }

    /** HPACK literal header fields without indexing, no Huffman (RFC 7541 section 6.2.2). */
    private static byte[] requestHeaders(String method, String path) {
        var out = new ByteArrayOutputStream();
        literal(out, ":method", method);
        literal(out, ":scheme", "http");
        literal(out, ":authority", "127.0.0.1");
        literal(out, ":path", path);
        return out.toByteArray();
    }

    private static void literal(ByteArrayOutputStream out, String name, String value) {
        out.write(0x00);
        byte[] n = name.getBytes(StandardCharsets.ISO_8859_1);
        out.write(n.length);
        out.write(n, 0, n.length);
        byte[] v = value.getBytes(StandardCharsets.ISO_8859_1);
        out.write(v.length);
        out.write(v, 0, v.length);
    }
}
