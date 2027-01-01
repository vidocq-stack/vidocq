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
package io.vidocq.microprofile.cyrano.internal.sse;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * An event stream takes a small number of events from the server that its subscriber has not asked for, whatever the
 * size of an event can be: it held 256 of them before it stopped reading, which is 256 times the maximum event size.
 */
@Timeout(30)
class SseEventPublisherBufferTest {

    /** The body: one buffer of one event for each unit of demand, counted. */
    private static final class CountingBody implements Flow.Publisher<List<ByteBuffer>> {
        final AtomicInteger delivered = new AtomicInteger();

        @Override
        public void subscribe(Flow.Subscriber<? super List<ByteBuffer>> subscriber) {
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override public void request(long n) {
                    // As the HTTP client delivers: from a thread of its own, which blocks when the stream does.
                    Thread.ofVirtual().start(() -> {
                        for (long i = 0; i < n; i++) {
                            delivered.incrementAndGet();
                            subscriber.onNext(List.of(ByteBuffer.wrap("data: x\n\n".getBytes(StandardCharsets.UTF_8))));
                        }
                    });
                }
                @Override public void cancel() { /* the test counts what was asked */ }
            });
        }
    }

    private record Response(Flow.Publisher<List<ByteBuffer>> body) implements HttpResponse<Flow.Publisher<List<ByteBuffer>>> {
        @Override public int statusCode() { return 200; }
        @Override public HttpRequest request() { return HttpRequest.newBuilder(URI.create("http://localhost/")).build(); }
        @Override public Optional<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(java.util.Map.of(), (_, _) -> true); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return URI.create("http://localhost/"); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    @Test
    void aSubscriberThatAsksForNothingHoldsAFewEventsNotHundreds() throws Exception {
        CountingBody body = new CountingBody();
        var publisher = new SseEventPublisher<String>(
                () -> CompletableFuture.completedFuture(new Response(body)),
                raw -> null, event -> "event");
        publisher.subscribe(new Flow.Subscriber<String>() {
            @Override public void onSubscribe(Flow.Subscription s) { /* asks for nothing */ }
            @Override public void onNext(String item) { /* never called: no demand */ }
            @Override public void onError(Throwable t) { /* not expected */ }
            @Override public void onComplete() { /* not expected */ }
        });
        // Nothing more is asked for: the wait lets the stream read as much as it is going to.
        assertFalse(new CountDownLatch(1).await(2, TimeUnit.SECONDS));
        assertTrue(body.delivered.get() <= 40, body.delivered.get() + " buffers read for a subscriber that asked for none");
    }
}
