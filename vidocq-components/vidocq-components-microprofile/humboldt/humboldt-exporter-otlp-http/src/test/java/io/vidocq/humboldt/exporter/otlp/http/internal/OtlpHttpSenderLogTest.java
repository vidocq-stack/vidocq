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
package io.vidocq.humboldt.exporter.otlp.http.internal;

import com.sun.net.httpserver.HttpServer;
import io.vidocq.humboldt.sdk.common.Clock;
import io.vidocq.humboldt.sdk.common.ExportContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the OTLP/HTTP sender writes in the application's log while the collector is down (BUG-20261205-65). */
class OtlpHttpSenderLogTest {

    private static final Logger LOG = Logger.getLogger(OtlpHttpSender.class.getName());

    private final AtomicLong nanos = new AtomicLong();
    private final AtomicInteger status = new AtomicInteger(503);
    private final AtomicReference<String> body = new AtomicReference<>("");
    /** {@code LEVEL message}, {@code INFO} and above: what an application sees by default. */
    private final List<String> lines = new CopyOnWriteArrayList<>();
    /** The thread context of every record, the {@code DEBUG} ones included. */
    private final List<Boolean> exporting = new CopyOnWriteArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord logRecord) {
            exporting.add(ExportContext.isExporting());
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
    private HttpServer server;
    private OtlpHttpSender sender;
    private String export;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] answer = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), answer.length == 0 ? -1 : answer.length);
            if (answer.length > 0) exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        String target = "127.0.0.1:" + server.getAddress().getPort() + "/v1/traces";
        export = "OTLP traces export to http://" + target;
        sender = OtlpHttpSender.builder()
                .setEndpoint(URI.create("http://user:secret@" + target + "?key=secret"))
                .setSignalLabel("traces")
                .setMaxRetries(1)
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
        LOG.removeHandler(handler);
        LOG.setLevel(null);
        sender.release();
        server.stop(0);
    }

    private boolean send() {
        return sender.send(new byte[0]).join(30, TimeUnit.SECONDS).isSuccess();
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
