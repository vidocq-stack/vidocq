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
package io.vidocq.microprofile.cyrano.internal;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.ResponseInfo;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The read timeout bounds the silence of the server, not the response (BUG-20261205-58). The server sends what the test
 * tells it to, and the time only passes when the test says so.
 */
class ReadTimeoutTest {

    private static final Duration TIMEOUT = Duration.ofHours(1);
    /** Longer than any run: only a test that fails waits that long. */
    private static final long NEVER_SECONDS = 30;
    private static final String HEADERS = "";
    private static final String END = "end";

    enum Call {
        SYNCHRONOUS {
            @Override
            CompletableFuture<String> start(CyranoHttpTransport transport, HttpRequest request,
                                            BodyHandler<String> handler) {
                var body = new CompletableFuture<String>();
                Thread.startVirtualThread(() -> {
                    try {
                        body.complete(transport.send(request, handler).body());
                    } catch (IOException | InterruptedException failure) {
                        body.completeExceptionally(failure);
                    }
                });
                return body;
            }
        },
        ASYNCHRONOUS {
            @Override
            CompletableFuture<String> start(CyranoHttpTransport transport, HttpRequest request,
                                            BodyHandler<String> handler) {
                return transport.sendAsync(request, handler).thenApply(HttpResponse::body);
            }
        };

        abstract CompletableFuture<String> start(CyranoHttpTransport transport, HttpRequest request,
                                                 BodyHandler<String> handler);
    }

    private final BlockingQueue<String> toSend = new LinkedBlockingQueue<>();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final ManualTimer timer = new ManualTimer();
    /** One permit for each thing the client has received, once it has written down when. */
    private final Semaphore received = new Semaphore(0);
    private HttpServer server;
    private HttpRequest request;
    private CyranoHttpTransport transport;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/", exchange -> {
            try {
                toSend.take();
                exchange.sendResponseHeaders(200, 0);
                try (var out = exchange.getResponseBody()) {
                    out.flush();
                    for (String piece = toSend.take(); !END.equals(piece); piece = toSend.take()) {
                        out.write(piece.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        request = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/")).build();
        transport = new CyranoHttpTransport(HttpClient.newHttpClient(), TIMEOUT, timer);
    }

    @AfterEach
    void stop() {
        transport.close();
        threads.shutdownNow();
        server.stop(0);
    }

    @ParameterizedTest
    @EnumSource
    void aBodyThatKeepsComingMayLastLongerThanTheTimeout(Call call) throws Exception {
        var body = call.start(transport, request, this::watched);
        timer.awaitAlarm();

        for (String piece : List.of(HEADERS, "a", "b", "c", "d", "e")) {
            timer.pass(percent(40));
            assertFalse(body.isDone(), () -> "ended before '" + piece + "'");
            sendAndAwait(piece);
        }
        toSend.add(END);

        assertEquals("abcde", body.get(NEVER_SECONDS, TimeUnit.SECONDS));
        assertTrue(timer.nanoTime() > 2 * TIMEOUT.toNanos(), "the call lasted less than two timeouts");
        Future<Void> alarm = timer.lastAlarm();
        assertThrows(CancellationException.class, () -> alarm.get(NEVER_SECONDS, TimeUnit.SECONDS));
    }

    @ParameterizedTest
    @EnumSource
    void aServerSilentBeforeTheHeadersEndsTheCall(Call call) throws Exception {
        var body = call.start(transport, request, this::watched);
        timer.awaitAlarm();

        timer.pass(percent(99));
        assertFalse(body.isDone());
        timer.pass(percent(1));

        assertTimedOut(body);
    }

    @ParameterizedTest
    @EnumSource
    void aServerSilentBetweenTwoPiecesEndsTheCall(Call call) throws Exception {
        var body = call.start(transport, request, this::watched);
        timer.awaitAlarm();
        sendAndAwait(HEADERS);
        timer.pass(percent(60));
        sendAndAwait("a");

        timer.pass(percent(99));
        assertFalse(body.isDone(), "99 % of the timeout since the last piece");
        timer.pass(percent(1));

        assertTimedOut(body);
    }

    /** The server of an event stream is silent for as long as it has nothing to say. */
    @Test
    void anEventStreamIsBoundedUntilItsHeadersOnly() throws Exception {
        var response = transport.sendForSse(request);
        toSend.add(HEADERS);
        var events = new Events();
        response.get(NEVER_SECONDS, TimeUnit.SECONDS).body().subscribe(events);

        timer.pass(TIMEOUT.multipliedBy(10));
        toSend.add("event");
        toSend.add(END);

        assertEquals("event", events.all.get(NEVER_SECONDS, TimeUnit.SECONDS));
    }

    private static Duration percent(int percent) {
        return TIMEOUT.multipliedBy(percent).dividedBy(100);
    }

    /**
     * The body as a string, and a permit for the headers and for each piece. The exchange writes the time down before
     * it hands them over: to wait for its reading of the time is not enough, the test may go on before it is written.
     */
    private BodySubscriber<String> watched(ResponseInfo headers) {
        BodySubscriber<String> text = HttpResponse.BodyHandlers.ofString().apply(headers);
        received.release();
        return new BodySubscriber<>() {

            @Override
            public CompletionStage<String> getBody() {
                return text.getBody();
            }

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                text.onSubscribe(subscription);
            }

            @Override
            public void onNext(List<ByteBuffer> piece) {
                text.onNext(piece);
                received.release();
            }

            @Override
            public void onError(Throwable failure) {
                text.onError(failure);
            }

            @Override
            public void onComplete() {
                text.onComplete();
            }
        };
    }

    private void sendAndAwait(String piece) throws InterruptedException {
        received.drainPermits();
        toSend.add(piece);
        assertTrue(received.tryAcquire(NEVER_SECONDS, TimeUnit.SECONDS), "not received");
    }

    private static void assertTimedOut(CompletableFuture<String> body) {
        var failure = assertThrows(CompletionException.class, body.orTimeout(NEVER_SECONDS, TimeUnit.SECONDS)::join);
        assertInstanceOf(HttpTimeoutException.class, failure.getCause());
    }

    private static final class Events implements Flow.Subscriber<List<ByteBuffer>> {
        private final StringBuilder received = new StringBuilder();
        private final CompletableFuture<String> all = new CompletableFuture<>();

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> piece) {
            piece.forEach(bytes -> received.append(StandardCharsets.UTF_8.decode(bytes)));
        }

        @Override
        public void onError(Throwable failure) {
            all.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            all.complete(received.toString());
        }
    }

    /** A time that passes when told to, and fires its alarms on the thread that tells it. */
    private static final class ManualTimer implements WatchedExchange.Timer {

        private record Alarm(long due, Runnable task, CompletableFuture<Void> future) {
        }

        private final Semaphore alarmsSet = new Semaphore(0);
        private final List<Alarm> alarms = new ArrayList<>();
        private long now;

        @Override
        public synchronized long nanoTime() {
            return now;
        }

        @Override
        public synchronized Future<Void> schedule(Runnable task, long delayNanos) {
            var alarm = new Alarm(now + delayNanos, task, new CompletableFuture<>());
            alarms.add(alarm);
            alarmsSet.release();
            return alarm.future();
        }

        void awaitAlarm() throws InterruptedException {
            assertTrue(alarmsSet.tryAcquire(NEVER_SECONDS, TimeUnit.SECONDS), "no alarm set");
        }

        synchronized Future<Void> lastAlarm() {
            return alarms.getLast().future();
        }

        void pass(Duration time) {
            List<Alarm> due;
            synchronized (this) {
                now += time.toNanos();
                due = alarms.stream().filter(alarm -> alarm.due() <= now && !alarm.future().isDone()).toList();
            }
            // An alarm that was cancelled in between does not run.
            due.stream().filter(alarm -> alarm.future().complete(null)).forEach(alarm -> alarm.task().run());
        }
    }
}
