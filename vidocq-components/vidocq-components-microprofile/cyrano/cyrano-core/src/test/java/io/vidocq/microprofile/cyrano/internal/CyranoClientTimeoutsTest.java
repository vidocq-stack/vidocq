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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * What a call waits for: the headers of the response, the silence of its body, and the call as a whole, each with its
 * own setting and a default (30 s, 60 s, none). The time only passes when the test says so.
 */
@Timeout(60)
class CyranoClientTimeoutsTest {

    private static final long NEVER_SECONDS = ReadTimeoutTest.NEVER_SECONDS;
    private static final String END = "end";
    private static final long SECOND = 1000;

    private final BlockingQueue<String> toSend = new LinkedBlockingQueue<>();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore received = new Semaphore(0);
    private final CountDownLatch secondHopSent = new CountDownLatch(1);
    private final ReadTimeoutTest.ManualTimer timer = new ReadTimeoutTest.ManualTimer();
    private HttpServer server;
    private URI base;
    private CyranoHttpTransport transport;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/", exchange -> {
            try {
                if (exchange.getRequestURI().getPath().equals("/moved")) {
                    timer.pass(Duration.ofSeconds(40));
                    exchange.getResponseHeaders().add("Location", "/a");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                    return;
                }
                if (exchange.getRequestURI().getPath().equals("/a")) {
                    secondHopSent.countDown();
                }
                toSend.take();
                if (exchange.getRequestURI().getPath().equals("/stream")) {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                }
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
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        transport = null;
    }

    @AfterEach
    void stop() {
        if (transport != null) {
            transport.close();
        }
        threads.shutdownNow();
        server.stop(0);
    }

    private CompletableFuture<HttpResponse<String>> call(String path, long headersMs, long bodyIdleMs, long callMs) {
        transport = new CyranoHttpTransport(HttpClient.newHttpClient(),
                new CyranoTimeouts(headersMs, bodyIdleMs, callMs), timer);
        return transport.sendAsync(HttpRequest.newBuilder(base.resolve(path)).build(), this::watched);
    }

    /**
     * The body as a string, and a permit for the headers and for each piece. The exchange writes the time down, and
     * sets the alarm of what it waits for next, before it hands them over.
     */
    private HttpResponse.BodySubscriber<String> watched(HttpResponse.ResponseInfo info) {
        HttpResponse.BodySubscriber<String> text = HttpResponse.BodyHandlers.ofString().apply(info);
        received.release();
        return new HttpResponse.BodySubscriber<>() {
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

    /** The server sends the headers, and the client has seen them. */
    private void headers() throws InterruptedException {
        sendAndAwait("");
    }

    private void piece(String piece) throws InterruptedException {
        sendAndAwait(piece);
    }

    /** The clock moves, and with it the alarms the exchange set. */
    private void pass(long ms) {
        timer.pass(Duration.ofMillis(ms));
    }

    private static String failureMessage(CompletableFuture<?> call) {
        CompletionException failure = assertThrows(CompletionException.class,
                call.orTimeout(NEVER_SECONDS, TimeUnit.SECONDS)::join);
        return assertInstanceOf(HttpTimeoutException.class, failure.getCause()).getMessage();
    }

    @Test
    void theHeadersHaveTheirOwnWait() throws Exception {
        var call = call("/a", 100 * SECOND, 10 * SECOND, 0);
        timer.awaitAlarm();

        pass(99 * SECOND);
        assertFalse(call.isDone());
        pass(SECOND);

        assertEquals("No response headers within 100000 ms", failureMessage(call));
    }

    @Test
    void theBodyHasItsOwnSilenceWhichTheHeadersWaitDoesNotLengthen() throws Exception {
        var call = call("/a", 1000 * SECOND, 10 * SECOND, 0);
        timer.awaitAlarm();
        headers();
        // The headers wait would run for a thousand seconds: the silence of the body is what counts now.
        pass(SECOND);
        pass(9 * SECOND);

        assertEquals("Nothing of the response body received for 10000 ms", failureMessage(call));
    }

    @Test
    void aPieceOfBodyStartsTheSilenceAgain() throws Exception {
        var call = call("/a", 30 * SECOND, 10 * SECOND, 0);
        timer.awaitAlarm();
        headers();
        for (String piece : new String[] {"a", "b", "c"}) {
            pass(9 * SECOND);
            assertFalse(call.isDone());
            piece(piece);
        }
        toSend.add(END);

        assertEquals("abc", call.get(NEVER_SECONDS, TimeUnit.SECONDS).body());
    }

    @Test
    void theCallDeadlineCutsAStreamOfPiecesShort() throws Exception {
        var call = call("/a", 0, 100 * SECOND, 50 * SECOND);
        timer.awaitAlarm();
        headers();
        for (int i = 0; i < 3; i++) {
            pass(10 * SECOND);
            piece("x");
        }

        pass(20 * SECOND);

        assertEquals("The call did not end within 50000 ms", failureMessage(call));
    }

    @Test
    void theHeadersWaitIsTheShorterOfTheHeadersTimeoutAndTheCallDeadline() throws Exception {
        var call = call("/a", 100 * SECOND, 100 * SECOND, 30 * SECOND);
        timer.awaitAlarm();

        pass(30 * SECOND);

        assertEquals("The call did not end within 30000 ms", failureMessage(call));
    }

    @Test
    void aBoundOfZeroIsNoBound() throws Exception {
        var call = call("/a", 0, 0, 0);

        pass(1_000_000 * SECOND);
        assertFalse(call.isDone());
        headers();
        pass(1_000_000 * SECOND);
        toSend.add("late");
        toSend.add(END);

        assertEquals("late", call.get(NEVER_SECONDS, TimeUnit.SECONDS).body());
    }

    @Test
    void anEventStreamIsNotHeldToTheSilenceOfItsBody() throws Exception {
        var call = call("/stream", 30 * SECOND, 10 * SECOND, 0);
        timer.awaitAlarm();
        headers();

        pass(1000 * SECOND);
        assertFalse(call.isDone(), "the silence of an event stream is not a fault");
        toSend.add("event");
        toSend.add(END);

        assertEquals("event", call.get(NEVER_SECONDS, TimeUnit.SECONDS).body());
    }

    @Test
    void anEventStreamIsStillHeldToTheCallDeadline() throws Exception {
        var call = call("/stream", 30 * SECOND, 10 * SECOND, 60 * SECOND);
        timer.awaitAlarm();
        headers();

        pass(60 * SECOND);

        assertEquals("The call did not end within 60000 ms", failureMessage(call));
    }

    @Test
    void theCallDeadlineCountsFromTheStartOfTheCallNotFromTheLastHop() throws Exception {
        long start = timer.nanoTime();
        pass(40 * SECOND);
        try (HttpClient client = HttpClient.newHttpClient()) {
            var exchange = new WatchedExchange<>(client, HttpRequest.newBuilder(base.resolve("/a")).build(),
                    HttpResponse.BodyHandlers.ofString(), new CyranoTimeouts(0, 0, 50 * SECOND), timer, start);
            timer.awaitAlarm();

            pass(10 * SECOND);

            assertEquals("The call did not end within 50000 ms", failureMessage(exchange.response()));
        }
    }

    /**
     * The first hop lasts 40 seconds of the test's clock and ends in a redirection. The second starts at second 40: its
     * wait for the headers, 45 seconds, starts again, and the call timeout, 50 seconds, still counts from the first
     * request.
     */
    @Test
    void aRedirectionRestartsTheHeadersWaitButNotTheCallTimeout() throws Exception {
        CyranoClientConfiguration following = new CyranoClientConfiguration();
        following.setFollowRedirects(true);
        transport = new CyranoHttpTransport(HttpClient.newHttpClient(), new CyranoTimeouts(45 * SECOND, 0, 50 * SECOND),
                timer, CyranoRedirects.of(following));
        var call = transport.sendAsync(HttpRequest.newBuilder(base.resolve("/moved")).build(), this::watched);
        assertTrue(secondHopSent.await(NEVER_SECONDS, TimeUnit.SECONDS));

        pass(5 * SECOND);
        assertFalse(call.isDone(), "45 seconds after the first request, 5 after the second");
        pass(5 * SECOND);

        assertEquals("The call did not end within 50000 ms", failureMessage(call));
    }

    // ---- the settings

    private static CyranoClientConfiguration configuration(Object... propertiesAndRead) {
        CyranoClientConfiguration configuration = new CyranoClientConfiguration();
        for (int i = 0; i + 1 < propertiesAndRead.length; i += 2) {
            configuration.putProperty((String) propertiesAndRead[i], propertiesAndRead[i + 1]);
        }
        return configuration;
    }

    @Test
    void theDefaultsAre30SecondsForTheHeadersAndAMinuteForTheBodyAndNoCallDeadline() {
        assertEquals(new CyranoTimeouts(30_000, 60_000, 0), CyranoTimeouts.of(configuration()));
    }

    @Test
    void theReadTimeoutReplacesBothDefaults() {
        CyranoClientConfiguration configuration = configuration();
        configuration.setReadTimeoutMs(5_000);

        assertEquals(new CyranoTimeouts(5_000, 5_000, 0), CyranoTimeouts.of(configuration));
    }

    @Test
    void aReadTimeoutOfZeroSwitchesBothOff() {
        CyranoClientConfiguration configuration = configuration();
        configuration.setReadTimeoutMs(0);

        assertEquals(new CyranoTimeouts(0, 0, 0), CyranoTimeouts.of(configuration));
        assertFalse(CyranoTimeouts.of(configuration).bounded());
    }

    @Test
    void eachPropertyWinsOverTheReadTimeoutAndTakesNumbersAndTheirText() {
        CyranoClientConfiguration configuration = configuration(CyranoTimeouts.HEADERS_TIMEOUT_PROPERTY, 1_000,
                CyranoTimeouts.BODY_IDLE_TIMEOUT_PROPERTY, " 2000 ", CyranoTimeouts.CALL_TIMEOUT_PROPERTY, 3_000L);
        configuration.setReadTimeoutMs(5_000);

        assertEquals(new CyranoTimeouts(1_000, 2_000, 3_000), CyranoTimeouts.of(configuration));
    }

    @Test
    void aNegativeOrNonNumericValueIsIgnored() {
        CyranoClientConfiguration configuration = configuration(CyranoTimeouts.HEADERS_TIMEOUT_PROPERTY, -5,
                CyranoTimeouts.BODY_IDLE_TIMEOUT_PROPERTY, "soon", CyranoTimeouts.CALL_TIMEOUT_PROPERTY, "1.5");

        assertEquals(new CyranoTimeouts(30_000, 60_000, 0), CyranoTimeouts.of(configuration));
    }

    @Test
    void aSystemPropertyIsTheDefaultOfEveryClientAndAClientPropertyWinsOverIt() {
        System.setProperty(CyranoTimeouts.CALL_TIMEOUT_PROPERTY, "7000");
        System.setProperty(CyranoTimeouts.HEADERS_TIMEOUT_PROPERTY, "8000");
        try {
            CyranoClientConfiguration configuration = configuration(CyranoTimeouts.HEADERS_TIMEOUT_PROPERTY, 100);

            assertEquals(new CyranoTimeouts(100, 60_000, 7_000), CyranoTimeouts.of(configuration));
        } finally {
            System.clearProperty(CyranoTimeouts.CALL_TIMEOUT_PROPERTY);
            System.clearProperty(CyranoTimeouts.HEADERS_TIMEOUT_PROPERTY);
        }
    }

    @Test
    void theTransportOfAClientReadsTheSettings() {
        CyranoClientConfiguration configuration = configuration(CyranoTimeouts.CALL_TIMEOUT_PROPERTY, 9_000);

        try (CyranoHttpTransport built = new CyranoHttpTransport(configuration)) {
            assertEquals(new CyranoTimeouts(30_000, 60_000, 9_000), built.timeouts());
        }
    }
}
