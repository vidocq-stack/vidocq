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
package io.vidocq.jakartaee.foy.internal;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.internal.bridge.ChappeServletBridge;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.dispatcher.FilterRegistry;
import io.vidocq.jakartaee.foy.internal.dispatcher.ServletDispatcher;
import io.vidocq.jakartaee.foy.internal.dispatcher.UrlPatternMatcher;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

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
 * response that carries no body on the wire (HEAD, 204, 304, a declared length of 0) once handed
 * chappe a body it never reads at its first commit: chappe ended the exchange while the servlet still
 * ran, so on HTTP/1.1 the servlet read the next request of the connection (another client's headers
 * behind a proxy), on HTTP/2 the stream's slot was freed, and the writes of the servlet never failed,
 * even after a stream reset or once the client left.
 */
@Timeout(90)
class ExchangeEndsWithPipelineEndToEndTest {

    /** How long a servlet waits for what must not happen while it still runs. */
    private static final long WINDOW_MILLIS = 500;
    /** How long a servlet waits for what must happen while it still runs. */
    private static final long BOUND_MILLIS = 10_000;

    /** The next request of the connection, another client's behind a proxy. */
    private static final String NEXT_REQUEST =
            "GET /next HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer bob-token\r\n\r\n";

    private static final byte[] H2_PREFACE ="PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int TYPE_HEADERS = 0x1;
    private static final int TYPE_RST_STREAM = 0x3;
    private static final int TYPE_SETTINGS = 0x4;
    private static final int FLAG_END_STREAM = 0x1;
    private static final int FLAG_END_HEADERS = 0x4;
    private static final int FLAG_ACK = 0x1;

    private Server server;

    /** Counted down when the next request of the connection reaches its servlet. */
    private final CountDownLatch nextServed = new CountDownLatch(1);
    /** Counted down by the client: it saw the end of the stream or of the connection, or it left. */
    private final CountDownLatch client = new CountDownLatch(1);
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
            "GET, /commit?length=0",
            "HEAD, /commit?async=true",
            "GET, /commit?status=204&async=true",
            "GET, /commit?length=0&async=true",
            "GET, /close",
            "GET, /close?async=true"
    })
    void http11TheNextRequestWaitsForThePipeline(String method, String target) throws Exception {
        int port = start(nextServed);
        try (var raw = new RawClient(port)) {
            raw.send(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\n\r\n" + NEXT_REQUEST);
            assertTrue(raw.readHead().startsWith("HTTP/1.1 "));
            assertEquals(method + " " + path(target) + " null during=false", seen.get(20, TimeUnit.SECONDS));
            raw.readUntil("next-body");
        }
    }

    /**
     * HTTP/1.1: a client that half-closes behind a pipelined request while the servlet still runs gets
     * that request served once the servlet returned, never before: the servlet's writes fail, and it
     * keeps reading its own request.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "HEAD, /stay",
            "GET, /stay?status=204",
            "GET, /stay?length=0",
            "HEAD, /stay?async=true"
    })
    void http11AClientThatHalfClosesBehindAPipelinedRequestGetsItAfterTheServlet(String method, String target)
            throws Exception {
        int port = start(client);
        try (var raw = new RawClient(port)) {
            raw.send(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice\r\n\r\n"
                    + NEXT_REQUEST);
            raw.shutdownOutput();
            assertTrue(raw.readHead().startsWith("HTTP/1.1 "));
            client.countDown();
            String recorded = seen.get(30, TimeUnit.SECONDS);
            if (target.contains("async")) {
                // The failed write ended the async cycle: the next request may be served while the
                // cycle's thread still runs, and that thread still reads its own request.
                assertTrue(recorded.startsWith(method + " /stay Bearer alice during="), recorded);
            } else {
                assertEquals(method + " /stay Bearer alice during=false", recorded);
            }
            raw.readUntil("next-body");
        }
    }

    /**
     * HTTP/1.1: a thread of the application that outlives the request (one {@code AsyncContext.start}
     * ran, which completes the cycle or sees it time out; a thread of the application's own that
     * completes it) neither holds the connection nor reads the next request: the next request is served
     * while it runs, and it still reads its own request (BUG-20261205-87). A committed response whose
     * cycle times out is aborted, so its connection serves no next request: that case is not here.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "HEAD, /outlive",
            "GET, /outlive?how=timeout",
            "HEAD, /outlive?how=executor",
            "GET, /outlive?how=executor",
            "GET, /outlive?how=executor&commit=true"
    })
    void http11AThreadThatOutlivesItsRequestReadsItsOwnWhileTheNextIsServed(String method, String target)
            throws Exception {
        int port = start(client);
        try (var raw = new RawClient(port)) {
            raw.send(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice\r\n\r\n"
                    + NEXT_REQUEST);
            raw.readUntil("next-body");
            assertEquals(method + " /outlive Bearer alice during=true", seen.get(30, TimeUnit.SECONDS));
        }
    }

    /**
     * HTTP/1.1: same with a committed GET whose servlet closed its body and still runs: the next request
     * is served once the servlet returned, never before.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/close", "/close?async=true"})
    void http11AClientThatHalfClosesAfterAClosedBodyGetsItAfterTheServlet(String target) throws Exception {
        int port = start(nextServed);
        try (var raw = new RawClient(port)) {
            raw.send("GET " + target + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice\r\n\r\n"
                    + NEXT_REQUEST);
            raw.shutdownOutput();
            assertTrue(raw.readHead().startsWith("HTTP/1.1 "));
            assertEquals("GET /close Bearer alice during=false", seen.get(20, TimeUnit.SECONDS));
            raw.readUntil("next-body");
        }
    }

    /**
     * HTTP/1.1: a servlet that answered a request with a body on a connection that closes after the
     * response, then reads that body, reads its own client's bytes only, never another connection's
     * (BUG-20261205-105): the connection waits for the servlet before it closes and gives its buffer back.
     */
    @ParameterizedTest(name = "async={0}")
    @ValueSource(booleans = {false, true})
    void http1AServletThatReadsItsBodyAfterAnsweringReadsItsOwnClientOnly(boolean async) throws Exception {
        int port = start(client);
        var first = new Socket();
        try (first) {
            first.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            first.setSoTimeout(20_000);
            var out = first.getOutputStream();
            out.write(("POST /early?async=" + async + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "Content-Length: 3000000\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            // 1.5 MiB, past the drain budget (1 MiB): sent from another thread, since nothing reads it
            // while the servlet waits
            Thread.ofVirtual().start(() -> sendQuietly(first, 24));
            var firstEnded = CompletableFuture.runAsync(() -> readQuietly(first));
            try {
                firstEnded.get(2 * WINDOW_MILLIS, TimeUnit.MILLISECONDS); // closed at once when nothing waits
            } catch (java.util.concurrent.TimeoutException _) {
                // the connection waits for the servlet
            }            try (var other = new RawClient(port)) {
                other.send("GET /victim HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
                other.readUntil("VICTIM-SECRET body");
            }
            client.countDown(); // the servlet reads its request body now
            assertEquals("own=true", seen.get(30, TimeUnit.SECONDS));
        }
    }

    /** Sends {@code fills} times 64 KiB of {@code 'a'}, then half-closes. */
    private static void sendQuietly(Socket socket, int fills) {
        byte[] fill = new byte[64 * 1024];
        java.util.Arrays.fill(fill, (byte) 'a');
        try {
            var out = socket.getOutputStream();
            for (int i = 0; i < fills; i++) out.write(fill);
            out.flush();
            socket.shutdownOutput();
        } catch (IOException _) {
            // the server closed the connection first: what it read is what counts
        }
    }

    private static void readQuietly(Socket socket) {
        try {
            socket.getInputStream().readAllBytes();
        } catch (IOException _) {
            // the end of the connection is all that is awaited
        }
    }

    /**
     * HTTP/1.1: a client that leaves while the servlet of a response with no body on the wire still runs
     * fails its writes, and leaves its request whole: the servlet reads it as before.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "HEAD, /stay",
            "GET, /stay?status=304",
            "HEAD, /stay?async=true"
    })
    void http11TheRequestOfARunningServletOutlivesItsClient(String method, String target) throws Exception {
        int port = start(client);
        try (var raw = new RawClient(port)) {
            raw.send(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice\r\n\r\n");
            assertTrue(raw.readHead().startsWith("HTTP/1.1 "));
        } // client gone (FIN)
        client.countDown();
        assertEquals(method + " /stay Bearer alice during=false", seen.get(30, TimeUnit.SECONDS));
    }

    /**
     * HTTP/1.x: on a connection that serves no next request, a body the servlet closed reaches its end at
     * once, while the servlet still runs: nothing waits for the pipeline.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "HTTP/1.1, true",
            "HTTP/1.0, false"
    })
    void http1AClosingConnectionEndsWithTheBody(String version, boolean connectionClose) throws Exception {
        int port = start(client);
        try (var raw = new RawClient(port)) {
            raw.send("GET /close?expect=end " + version + "\r\nHost: localhost\r\n"
                    + (connectionClose ? "Connection: close\r\n" : "") + "\r\n");
            assertTrue(raw.readHead().startsWith("HTTP/1."));
            raw.readAll();
            client.countDown();
            assertTrue(raw.received().contains("closed"), raw.received());
            assertEquals("GET /close null during=true", seen.get(20, TimeUnit.SECONDS));
        }
    }

    /**
     * HTTP/1.1: a client that leaves while the servlet of a HEAD still runs fails the servlet's next
     * write, as for a GET; also when it left before the head was written.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/stream", "/stream?async=true", "/stream?status=204", "/stream?gate=true"})
    void http11AClientThatLeavesFailsTheWritesOfABodilessResponse(String target) throws Exception {
        int port = start(client);
        String method = target.contains("status") ? "GET" : "HEAD";
        try (var raw = new RawClient(port)) {
            raw.send(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\n\r\n");
            if (!target.contains("gate")) assertTrue(raw.readHead().startsWith("HTTP/1.1 "));
        } // client gone (FIN)
        client.countDown(); // opens the gate: the servlet commits once the client is gone
        assertEquals("write failed", seen.get(30, TimeUnit.SECONDS));
    }

    /** HTTP/2: the stream ends with the pipeline, so it holds its slot of the concurrent streams until then. */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "HEAD, /commit",
            "GET, /commit?status=204",
            "GET, /commit?status=304",
            "GET, /commit?length=0",
            "HEAD, /commit?async=true",
            "GET, /commit?status=304&async=true"
    })
    void http2TheStreamEndsWithThePipeline(String method, String target) throws Exception {
        int port = start(client);
        try (var socket = h2Socket(port)) {
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());
            sendPrefaceAndSettings(in, out);
            writeFrame(out, TYPE_HEADERS, FLAG_END_HEADERS | FLAG_END_STREAM, 1, requestHeaders(method, target));
            out.flush();
            awaitFrame(in, 1, FLAG_END_STREAM);
            client.countDown();
            assertEquals(method + " " + path(target) + " null during=false", seen.get(20, TimeUnit.SECONDS));
        }
    }

    /**
     * HTTP/2: a stream reset reaches the servlet that streams into a body the wire does not carry (no
     * body on the wire, or past its declared length): its next write fails, as it would within the body,
     * so a loop that writes until a write fails ends.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "HEAD, /stream",
            "GET, /stream?status=204",
            "GET, /stream?length=0",
            "GET, /stream?length=1024",
            "HEAD, /stream?async=true",
            "GET, /stream?status=304&async=true"
    })
    void http2AResetFailsTheNextWrite(String method, String target) throws Exception {
        int port = start(client);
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
     * {@code /commit} commits (HEAD, the {@code status} or {@code length} parameter) and then waits for
     * {@code during}, and records its own request as it reads it then; {@code /close} does the same
     * after closing a committed GET body; {@code /stream} commits then writes until a write fails, once
     * {@code during} opened its gate ({@code gate=true}); {@code /next} answers the next request of the
     * connection.
     */
    private int start(CountDownLatch during) {
        HttpServlet commit = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) {
                run(req, () -> {
                    head(req, resp);
                    resp.flushBuffer();
                    recordRequest(req, during, WINDOW_MILLIS);
                });
            }
        };
        HttpServlet close = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) {
                run(req, () -> {
                    resp.setContentType("text/plain");
                    var body = resp.getOutputStream();
                    try {
                        body.write("closed".getBytes(StandardCharsets.US_ASCII));
                        body.flush(); // committed: the body is live, and the close ends it on the wire
                        body.close();
                    } catch (IOException _) {
                        // a client that half-closed may beat these writes on a loaded machine: they fail, by design
                    }
                    recordRequest(req, during, "end".equals(req.getParameter("expect")) ? BOUND_MILLIS : WINDOW_MILLIS);
                });
            }
        };
        HttpServlet stream = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) {
                run(req, () -> {
                    if ("true".equals(req.getParameter("gate"))) {
                        assertTrue(during.await(BOUND_MILLIS, TimeUnit.MILLISECONDS));
                    }
                    head(req, resp);
                    seen.complete(flushFails(resp) || writesFail(resp) ? "write failed" : "no write failed");
                });
            }
        };
        HttpServlet stay = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) {
                run(req, () -> {
                    head(req, resp);
                    boolean failed = flushFails(resp);
                    assertTrue(during.await(BOUND_MILLIS, TimeUnit.MILLISECONDS));
                    if (!failed && !writesFail(resp)) {
                        seen.complete("no write failed");
                        return;
                    }
                    recordRequest(req, nextServed, WINDOW_MILLIS);
                });
            }
        };
        HttpServlet early = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) {
                run(req, () -> {
                    var body = resp.getOutputStream();
                    body.write("ok".getBytes(StandardCharsets.US_ASCII));
                    body.flush();
                    body.close();
                    assertTrue(during.await(BOUND_MILLIS, TimeUnit.MILLISECONDS));
                    seen.complete("own=" + readsOnly(req, (byte) 'a'));
                });
            }
        };
        HttpServlet victim = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                resp.setContentType("text/plain");
                resp.setHeader("Set-Cookie", "session=VICTIM-SECRET-COOKIE");
                resp.getWriter().write("VICTIM-SECRET body");
            }
        };
        // /outlive: a thread that outlives the request reads it once the next request was served.
        HttpServlet outlive = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                if ("HEAD".equals(req.getMethod()) || req.getParameter("commit") != null) resp.flushBuffer();
                var async = req.startAsync();
                Runnable late = () -> perform(() -> recordRequest(req, nextServed, BOUND_MILLIS));
                switch (String.valueOf(req.getParameter("how"))) {
                    case "timeout" -> {
                        async.setTimeout(200);
                        async.start(late);
                    }
                    case "executor" -> Thread.ofVirtual().start(() -> {
                        async.complete();
                        late.run();
                    });
                    default -> async.start(() -> {
                        async.complete();
                        late.run();
                    });
                }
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
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/stay"), stay, "stay"),
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/early"), early, "early"),
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/victim"), victim, "victim"),
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/outlive"), outlive, "outlive", true),
                new ServletDispatcher.Mapping(UrlPatternMatcher.of("/next"), next, "next"));
        var bridge = new ChappeServletBridge(new ServletDispatcher(mappings),
                new FilterRegistry(List.of()), TestSecurity.permitAll(new VidocqServletContext("/")), null, "/");
        var r = TestServerLauncher.start(bridge);
        server = r.server;
        return r.port;
    }

    /** The status ({@code status} parameter) and the declared length ({@code length} parameter). */
    private static void head(HttpServletRequest req, HttpServletResponse resp) {
        String status = req.getParameter("status");
        if (status != null) resp.setStatus(Integer.parseInt(status));
        String length = req.getParameter("length");
        if (length != null) resp.setContentLength(Integer.parseInt(length));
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
        } catch (IOException | RuntimeException | AssertionError e) {
            seen.complete("failed: " + e);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            seen.complete("interrupted");
        }
    }

    /** Waits up to {@code millis} for {@code during}, then reads the request. */
    private void recordRequest(HttpServletRequest req, CountDownLatch during, long millis) throws InterruptedException {
        boolean happened = during.await(millis, TimeUnit.MILLISECONDS);
        seen.complete(req.getMethod() + " " + req.getRequestURI() + " " + req.getHeader("Authorization")
                + " during=" + happened);
    }

    /**
     * Reads the request body to its end or to a failed read: whether it read at least one byte, and only
     * {@code expected} bytes.
     */
    private static boolean readsOnly(HttpServletRequest req, byte expected) throws IOException {
        var in = req.getInputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                for (int i = 0; i < n; i++) {
                    if (buf[i] != expected) return false;
                }
                total += n;
            }
        } catch (IOException _) {
            // the client stopped sending before the declared length: what was read is what counts
        }
        return total > 0;
    }

    /**
     * Flushes the response: whether that failed. It commits the head; when the client half-closed or left
     * before, which a loaded machine makes likely, this first write fails as the next ones would.
     */
    private static boolean flushFails(HttpServletResponse resp) {
        try {
            resp.flushBuffer();
            return false;
        } catch (IOException _) {
            return true;
        }
    }

    /** Writes until a write fails, for at most 20 seconds: whether one failed. */
    private static boolean writesFail(HttpServletResponse resp) throws IOException {
        var body = resp.getOutputStream();
        byte[] chunk = new byte[1024];
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try {
            while (System.nanoTime() < deadline) {
                body.write(chunk);
                body.flush();
            }
        } catch (IOException _) {
            return true;
        }
        return false;
    }

    private static String path(String target) {
        int query = target.indexOf('?');
        return query < 0 ? target : target.substring(0, query);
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
