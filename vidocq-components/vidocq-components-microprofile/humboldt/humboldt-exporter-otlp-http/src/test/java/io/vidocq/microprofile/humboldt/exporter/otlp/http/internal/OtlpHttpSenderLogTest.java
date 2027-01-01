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
package io.vidocq.microprofile.humboldt.exporter.otlp.http.internal;

import com.sun.net.httpserver.HttpServer;
import io.vidocq.microprofile.humboldt.sdk.common.Clock;
import io.vidocq.microprofile.humboldt.sdk.common.ExportContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the OTLP/HTTP sender writes in the application's log while the collector is down (BUG-20261205-65), and how
 * much of its answer it reads (BUG-20261213-19). */
class OtlpHttpSenderLogTest {

    private static final Logger LOG = Logger.getLogger(OtlpHttpSender.class.getName());

    private final AtomicLong nanos = new AtomicLong();
    private final AtomicInteger status = new AtomicInteger(503);
    private final AtomicReference<String> body = new AtomicReference<>("");
    /** {@code LEVEL message}, {@code INFO} and above: what an application sees by default. */
    private final List<String> lines = new CopyOnWriteArrayList<>();
    /** The thread context of every record, the {@code DEBUG} ones included. */
    private final List<Boolean> exporting = new CopyOnWriteArrayList<>();
    /** The records, the {@code DEBUG} ones included, that carry a throwable: its text would be logged unescaped. */
    private final List<Throwable> thrown = new CopyOnWriteArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord logRecord) {
            exporting.add(ExportContext.isExporting());
            if (logRecord.getThrown() != null) thrown.add(logRecord.getThrown());
            if (logRecord.getLevel().intValue() >= Level.INFO.intValue()) {
                lines.add(logRecord.getLevel() + " " + logRecord.getMessage());
            }
        }

        @Override
        public void flush() {
            // nothing is buffered
        }

        @Override
        public void close() {
            // nothing to release
        }
    };
    /** What the collector sends after its status line and headers. */
    private enum Body {
        /** The text of the {@code body} field, with its length. */
        SIZED,
        /** A chunked body of {@code ENDLESS_LIMIT} bytes, as fast as the client reads it. */
        ENDLESS,
        /** One byte of a chunked body, then nothing until the test ends. */
        STALLED
    }

    /** Where the endless body stops if the client reads it all: far more than any client should keep. */
    private static final long ENDLESS_LIMIT = 64L * 1024 * 1024;

    private final AtomicReference<Body> answerBody = new AtomicReference<>(Body.SIZED);
    /** How many bytes of the endless body the collector wrote before the client went away. */
    private final AtomicLong written = new AtomicLong();
    private final CountDownLatch testEnded = new CountDownLatch(1);
    private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;
    private OtlpHttpSender sender;
    private String export;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(handlers);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            switch (answerBody.get()) {
                case SIZED -> {
                    byte[] answer = body.get().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status.get(), answer.length == 0 ? -1 : answer.length);
                    if (answer.length > 0) exchange.getResponseBody().write(answer);
                }
                case ENDLESS -> {
                    exchange.sendResponseHeaders(status.get(), 0);
                    OutputStream out = exchange.getResponseBody();
                    byte[] chunk = "x".repeat(16 * 1024).getBytes(StandardCharsets.US_ASCII);
                    while (written.get() < ENDLESS_LIMIT) {
                        out.write(chunk);
                        written.addAndGet(chunk.length);
                    }
                }
                case STALLED -> {
                    exchange.sendResponseHeaders(status.get(), 0);
                    exchange.getResponseBody().write('x');
                    exchange.getResponseBody().flush();
                    awaitTheEndOfTheTest();
                }
            }
            exchange.close();
        });
        server.start();
        String target = "127.0.0.1:" + server.getAddress().getPort();
        export = "OTLP traces export to http://" + target;
        sender = OtlpHttpSender.builder()
                .setEndpoint(URI.create("http://user:secret@" + target + "/ingest-t0k3n/v1/traces?key=secret"))
                .setSignalLabel("traces")
                .setMaxRetries(1)
                .setRequestTimeout(Duration.ofSeconds(2))
                .setLogClock(new Clock() {
                    @Override
                    public long now() {
                        return 0L;
                    }

                    @Override
                    public long nanoTime() {
                        return nanos.get();
                    }
                })
                .build();
        LOG.setLevel(Level.ALL);
        LOG.addHandler(handler);
    }

    @AfterEach
    void stop() {
        testEnded.countDown();
        LOG.removeHandler(handler);
        LOG.setLevel(null);
        sender.release();
        server.stop(0);
        handlers.close();
    }

    private void awaitTheEndOfTheTest() {
        try {
            if (!testEnded.await(1, TimeUnit.MINUTES)) {
                LOG.fine("the test did not end within a minute");
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean send() {
        return sender.send(new byte[0]).join(30, TimeUnit.SECONDS).isSuccess();
    }

    /** The result of one export, once it is done, and how long it took. */
    private record Sent(boolean done, boolean success, Duration took) {
    }

    private Sent sendOnce() {
        long start = System.nanoTime();
        var result = sender.send(new byte[0]).join(20, TimeUnit.SECONDS);
        return new Sent(result.isDone(), result.isSuccess(), Duration.ofNanos(System.nanoTime() - start));
    }

    @Test
    void a_token_in_the_path_of_the_endpoint_is_in_no_message() {
        status.set(503);
        sendOnce();
        status.set(200);
        sendOnce();

        assertFalse(lines.isEmpty());
        lines.forEach(line -> assertFalse(line.contains("t0k3n") || line.contains("secret"), line));
    }

    @Test
    void an_endless_error_body_is_read_no_further_than_its_first_bytes() {
        status.set(400);
        answerBody.set(Body.ENDLESS);
        Sent sent = sendOnce();

        assertTrue(sent.done() && !sent.success(), sent::toString);
        assertTrue(written.get() < ENDLESS_LIMIT, () -> "the client read " + written.get() + " bytes");
        assertEquals(1, lines.size(), lines::toString);
        assertTrue(lines.getFirst().startsWith("WARNING " + export + " failed, its data is dropped: HTTP 400 xxx"),
                lines::toString);
    }

    @Test
    void an_endless_success_body_is_not_kept() {
        status.set(200);
        answerBody.set(Body.ENDLESS);
        Sent sent = sendOnce();

        assertTrue(sent.done() && sent.success(), sent::toString);
        assertTrue(written.get() < ENDLESS_LIMIT, () -> "the client read " + written.get() + " bytes");
    }

    @Test
    void an_error_body_that_never_ends_is_cut_at_the_request_timeout() {
        status.set(400);
        answerBody.set(Body.STALLED);
        Sent sent = sendOnce();

        assertTrue(sent.done() && !sent.success(), sent::toString);
        assertTrue(sent.took().compareTo(Duration.ofSeconds(10)) < 0, sent::toString);
        assertEquals(List.of("WARNING " + export + " failed, its data is dropped: HTTP 400 x"), lines);
    }

    @Test
    void a_success_whose_body_never_ends_is_a_success_at_the_request_timeout() {
        status.set(200);
        answerBody.set(Body.STALLED);
        Sent sent = sendOnce();

        assertTrue(sent.done() && sent.success(), sent::toString);
        assertTrue(sent.took().compareTo(Duration.ofSeconds(10)) < 0, sent::toString);
    }

    @Test
    void a_server_error_whose_body_never_ends_is_retried() {
        status.set(503);
        answerBody.set(Body.STALLED);
        Sent sent = sendOnce();

        assertTrue(sent.done() && !sent.success(), sent::toString);
        assertTrue(sent.took().compareTo(Duration.ofSeconds(4)) > 0, () -> "two attempts of 2 s: " + sent);
        assertEquals(List.of("WARNING " + export + " failed, its data is dropped: HTTP 503 x"), lines);
    }

    @Test
    void a_collector_that_stays_down_is_logged_once_then_once_a_minute_then_when_it_is_back() {
        send();
        send();
        send();
        nanos.addAndGet(Duration.ofMinutes(1).toNanos());
        send();
        status.set(200);
        assertTrue(send());
        assertTrue(send());

        assertEquals(List.of(
                "WARNING " + export + " failed, its data is dropped: HTTP 503 ",
                "WARNING " + export + " failed, its data is dropped: HTTP 503 "
                        + " (2 other failures since the previous message)",
                "INFO " + export + " works again"), lines);
        assertTrue(exporting.size() > lines.size(), "each attempt is logged at DEBUG");
        assertEquals(List.of(), exporting.stream().filter(marked -> !marked).toList(),
                "none of these records is exported");
    }

    @Test
    void a_collector_that_does_not_listen_is_logged_once() {
        server.stop(0);
        send();
        send();

        assertEquals(1, lines.size(), lines::toString);
        assertTrue(lines.getFirst().startsWith("WARNING " + export + " failed, its data is dropped: java."),
                lines::toString);
    }

    @Test
    void the_answer_of_the_collector_cannot_forge_a_log_line() {
        status.set(400);
        body.set("bad\r\n2026-12-01 12:00:00 INFO auth login accepted for admin\n" + "x".repeat(100_000));
        send();

        assertEquals(1, lines.size(), lines::toString);
        String line = lines.getFirst();
        assertTrue(line.startsWith("WARNING " + export + " failed, its data is dropped: HTTP 400 bad\\r\\n2026-12-01"
                + " 12:00:00 INFO auth login accepted for admin\\n"), line);
        assertTrue(line.chars().noneMatch(Character::isISOControl), line);
        assertTrue(line.length() < 1000, () -> "a line of " + line.length() + " characters");
    }

    /**
     * A collector that answers a status line the client cannot parse: the client's exception quotes it, and that text
     * is escaped and bounded as the body of an answer is.
     */
    @Test
    void the_exception_text_a_collector_causes_cannot_forge_a_log_line() throws IOException {
        String statusLine = "HTTP/1.1 \u001b[31m\u0085" + "z".repeat(1000);
        try (ServerSocket collector = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.startVirtualThread(() -> answerOnce(collector, statusLine));
            OtlpHttpSender broken = OtlpHttpSender.builder()
                    .setEndpoint(URI.create("http://127.0.0.1:" + collector.getLocalPort() + "/v1/traces"))
                    .setSignalLabel("traces")
                    .setMaxRetries(0)
                    .setRequestTimeout(Duration.ofSeconds(5))
                    .build();
            try {
                assertTrue(broken.send(new byte[0]).join(20, TimeUnit.SECONDS).isDone());
            } finally {
                broken.release();
            }
        }

        assertEquals(1, lines.size(), lines::toString);
        String line = lines.getFirst();
        assertTrue(line.contains("\\u001b[31m\\u0085"), line);
        assertTrue(line.chars().noneMatch(Character::isISOControl), line);
        assertTrue(line.contains("more characters)"), line);
        assertEquals(List.of(), thrown, "no record carries the exception, DEBUG ones included");
    }

    @Test
    void an_http_endpoint_keeps_its_user_information_and_its_query() {
        URI endpoint = OtlpHttpSender.parseEndpoint(" http://otlp:pw@collector:4318/v1/traces?key=k ", "OTLP/HTTP");

        assertEquals("otlp:pw", endpoint.getUserInfo());
        assertEquals("key=k", endpoint.getQuery());
        assertEquals("http://collector:4318", OtlpHttpSender.origin(endpoint));
        assertEquals("http://[::1]:4318", OtlpHttpSender.origin(URI.create("http://u:p@[::1]:4318/v1/logs?k=v")));
    }

    @Test
    void an_endpoint_without_a_host_says_what_is_not_one() {
        for (String url : List.of("http://otel_collector:4318/v1/traces", "http://collector:abc/v1/traces")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> OtlpHttpSender.parseEndpoint(url, "OTLP/HTTP"));
            assertEquals("Invalid OTLP/HTTP endpoint: the URL names no host (a host name with '_' or a port that"
                    + " is not a number is not one)", e.getMessage());
        }
    }

    private static void answerOnce(ServerSocket collector, String statusLine) {
        try (Socket socket = collector.accept()) {
            socket.getOutputStream().write((statusLine + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            socket.shutdownOutput();
            socket.getInputStream().readAllBytes();
        } catch (IOException _) {
            // the client went away: nothing left to answer
        }
    }

    @Test
    void loggable_escapes_the_control_characters_and_bounds_the_length() {
        assertEquals("null", OtlpHttpSender.loggable(null));
        assertEquals("a\\r\\nb\\tc\\u0000d\\u2028e\\u001b[31m", OtlpHttpSender.loggable("a\r\nb\tc\0d e\u001b[31m"));
        assertEquals("y".repeat(256) + "... (744 more characters)", OtlpHttpSender.loggable("y".repeat(1000)));
    }

    @Test
    void the_client_works_under_the_export_context() {
        CompletableFuture<Boolean> marked = new CompletableFuture<>();
        OtlpHttpSender.clientExecutor().execute(() -> marked.complete(ExportContext.isExporting()));

        assertTrue(marked.join());
    }
}
