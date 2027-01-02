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
package io.vidocq.jakartaee.cassini.chappe;

import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpAdapter;
import io.vidocq.jakartaee.cassini.spi.http.CassiniHttpExchange;
import io.vidocq.transport.chappe.api.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Chappe never reads the body of the answer to a {@code HEAD}, so it releases it at once. The resource method that
 * streams it (an SSE resource) keeps running on a thread of its own and keeps the request it reads, while Chappe reads
 * the next request pipelined on the connection into that same request object. The body Cassini hands Chappe for a
 * streamed response now waits in its release, for a bounded time, for the method to end, as Foy's hold does for the
 * Servlet bridge; past the bound the connection is closed instead of reused.
 */
@Timeout(60)
class StreamedResponseReleaseTest {

    private final List<String> order = new CopyOnWriteArrayList<>();
    private final CountDownLatch letTheMethodEnd = new CountDownLatch(1);
    private Server server;

    @AfterEach
    void tearDown() {
        letTheMethodEnd.countDown();
        if (server != null) server.stop();
    }

    /** /events streams one event and runs until told (or for {@code runMillis}); /next answers at once. */
    private final class Engine implements CassiniHttpAdapter {
        private final long runMillis;

        Engine(long runMillis) {
            this.runMillis = runMillis;
        }

        @Override
        public CompletionStage<Void> dispatch(CassiniHttpExchange exchange) {
            if (!exchange.routingPath().equals("/events")) {
                order.add("next");
                exchange.setStatus(200);
                exchange.responseHeaders().put("Content-Type", List.of("text/plain"));
                try {
                    exchange.responseBody().write("hello".getBytes(StandardCharsets.UTF_8));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return CompletableFuture.completedFuture(null);
            }
            var sink = exchange.openForStreaming(200, Map.of("Content-Type", List.of("text/event-stream")));
            sink.writeChunk("data: 1\n\n".getBytes(StandardCharsets.UTF_8));
            sink.flush();
            order.add("events started");
            try {
                letTheMethodEnd.await(runMillis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            order.add("events ended");
            sink.close();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public boolean mayStream() {
            return true;
        }
    }

    private void start(long runMillis, long boundMillis) {
        var adapter = new ChappeHttpAdapter(new Engine(runMillis), ChappeHttpAdapter.Scoped.IDENTITY,
                io.vidocq.transport.chappe.api.Response::builder, boundMillis);
        server = Server.builder().host("127.0.0.1").port(0).handler(adapter).build();
        server.start();
    }

    /** A HEAD of the stream and, pipelined behind it, a GET of /next that closes the connection. */
    private String pipelined() throws Exception {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(20_000);
            String requests = """
                    HEAD /events HTTP/1.1\r
                    Host: x\r
                    \r
                    GET /next HTTP/1.1\r
                    Host: x\r
                    Connection: close\r
                    \r
                    """;
            socket.getOutputStream().write(requests.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void theNextRequestOfTheConnectionWaitsForTheMethodThatStreamsTheAnswerToAHead() throws Exception {
        start(800, 10_000);

        String wire = pipelined();

        assertEquals(List.of("events started", "events ended", "next"), order);
        assertTrue(wire.contains("hello"), wire);
    }

    @Test
    void pastTheBoundTheConnectionIsClosedAndTheNextRequestIsNeverRead() throws Exception {
        start(20_000, 300);

        String wire = pipelined();

        assertFalse(order.contains("next"), order.toString());
        assertTrue(wire.startsWith("HTTP/1.1 200"), wire);
        assertFalse(wire.contains("hello"), wire);
    }

    @Test
    void aStreamedResponseThatEndsOnItsOwnIsNotHeldBack() throws Exception {
        start(0, 10_000);
        long started = System.nanoTime();
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(20_000);
            socket.getOutputStream().write(("GET /events HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String wire = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(wire.contains("data: 1"), wire);
        }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000);
    }

    @Test
    void theBoundComesFromTheSystemPropertyAndFallsBackToTheDefault() {
        String previous = System.getProperty(ChappeHttpAdapter.STREAM_END_TIMEOUT);
        try {
            System.setProperty(ChappeHttpAdapter.STREAM_END_TIMEOUT, "250");
            var configured = new ChappeHttpAdapter(new Engine(0), ChappeHttpAdapter.Scoped.IDENTITY);
            System.setProperty(ChappeHttpAdapter.STREAM_END_TIMEOUT, "0");
            var invalid = new ChappeHttpAdapter(new Engine(0), ChappeHttpAdapter.Scoped.IDENTITY);

            assertEquals(250, configured.streamEndTimeoutMs());
            assertEquals(5_000, invalid.streamEndTimeoutMs());
        } finally {
            if (previous == null) System.clearProperty(ChappeHttpAdapter.STREAM_END_TIMEOUT);
            else System.setProperty(ChappeHttpAdapter.STREAM_END_TIMEOUT, previous);
        }
    }
}
