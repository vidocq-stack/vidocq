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
import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * While the collector does not answer, the OTLP/HTTP sender runs a bounded number of exports, each with its thread and
 * its connection, and drops the batches past that bound: counted, and logged at a bounded rate.
 */
class OtlpHttpSenderBoundTest {

    private static final int BOUND = 3;
    private static final int BATCHES = 10;
    private static final Logger LOG = Logger.getLogger(OtlpHttpSender.class.getName());
    /** The time never moves: one warning at most, whatever the number of failures. */
    private static final Clock FROZEN = new Clock() {
        @Override
        public long now() {
            return 0L;
        }

        @Override
        public long nanoTime() {
            return 0L;
        }
    };

    /** The collector is down: it takes each request, then answers none until the test lets it. */
    private final CountDownLatch collectorBack = new CountDownLatch(1);
    private final Semaphore arrived = new Semaphore(0);
    private final AtomicInteger concurrent = new AtomicInteger();
    private final AtomicInteger maxConcurrent = new AtomicInteger();
    private final AtomicInteger received = new AtomicInteger();
    private final List<String> warnings = new CopyOnWriteArrayList<>();
    private final List<String> infos = new CopyOnWriteArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord logRecord) {
            if (logRecord.getLevel().intValue() >= Level.WARNING.intValue()) warnings.add(logRecord.getMessage());
            if (Level.INFO.equals(logRecord.getLevel())) infos.add(logRecord.getMessage());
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
    private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;
    private OtlpHttpSender sender;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(handlers);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            received.incrementAndGet();
            int now = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            arrived.release();
            try {
                collectorBack.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            concurrent.decrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        LOG.addHandler(handler);
        sender = OtlpHttpSender.builder()
                .setEndpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/traces"))
                .setSignalLabel("traces")
                .setRequestTimeout(Duration.ofSeconds(30))
                .setMaxRetries(0)
                .setMaxConcurrentExports(BOUND)
                .setLogClock(FROZEN)
                .build();
    }

    @AfterEach
    void stop() {
        collectorBack.countDown();
        LOG.removeHandler(handler);
        sender.release();
        server.stop(0);
        handlers.shutdownNow();
    }

    @Test
    void a_collector_that_does_not_answer_holds_no_more_exports_than_the_bound() throws InterruptedException {
        List<CompletableResultCode> results = new ArrayList<>();
        for (int i = 0; i < BATCHES; i++) {
            results.add(sender.send(new byte[] {1}));
        }

        assertTrue(arrived.tryAcquire(BOUND, 10, TimeUnit.SECONDS), "the exports within the bound reach the collector");
        long dropped = results.stream().filter(r -> r.isDone() && !r.isSuccess()).count();
        assertEquals(BATCHES - BOUND, dropped, "the batches past the bound fail at once");
        assertEquals(BATCHES - BOUND, sender.droppedBatches());
        assertEquals(1, warnings.size(), () -> "one warning, at the bounded rate: " + warnings);
        assertTrue(warnings.getFirst().contains("dropped"), warnings::toString);

        collectorBack.countDown();
        assertTrue(sender.flush().join(10, TimeUnit.SECONDS).isSuccess(), "the exports in flight complete");
        assertEquals(BOUND, received.get(), "no dropped batch reached the collector");
        assertEquals(BOUND, maxConcurrent.get(), "requests held by the collector at once");
    }

    @Test
    void the_bound_frees_once_the_collector_answers() throws InterruptedException {
        for (int i = 0; i < BOUND; i++) {
            sender.send(new byte[] {1});
        }
        assertTrue(arrived.tryAcquire(BOUND, 10, TimeUnit.SECONDS));
        assertFalse(sender.send(new byte[] {1}).isSuccess(), "past the bound");

        collectorBack.countDown();
        assertTrue(sender.flush().join(10, TimeUnit.SECONDS).isSuccess());
        CompletableResultCode later = sender.send(new byte[] {1}).join(10, TimeUnit.SECONDS);

        assertTrue(later.isSuccess(), "a batch sent once the exports ended is sent");
        assertEquals(1, sender.droppedBatches());
        assertTrue(infos.isEmpty(), () -> "the collector never failed, it cannot work again: " + infos);
    }

    @Test
    void a_bound_below_one_is_refused() {
        OtlpHttpSender.Builder builder = OtlpHttpSender.builder();
        assertThrows(IllegalArgumentException.class, () -> builder.setMaxConcurrentExports(0));
    }
}
