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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.microprofile.cyrano.internal.sse.SseEventPublisher;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The HTTP exchange of an event stream is released when the last subscriber cancels, whether the response has
 * arrived or not, and stays open while another subscriber is still listening.
 */
@Timeout(30)
class CyranoSseReleaseOnCancelTest {

    /** A response body that records whether the event stream cancelled it, and does what {@code beforeSubscribe} says first. */
    private static final class RecordingBody implements Flow.Publisher<List<ByteBuffer>> {
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicInteger subscribed = new AtomicInteger();
        private final Runnable beforeSubscribe;

        RecordingBody(Runnable beforeSubscribe) {
            this.beforeSubscribe = beforeSubscribe;
        }

        @Override
        public void subscribe(Flow.Subscriber<? super List<ByteBuffer>> subscriber) {
            subscribed.incrementAndGet();
            beforeSubscribe.run();
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override public void request(long n) { /* the server sends nothing */ }
                @Override public void cancel() { cancelled.set(true); }
            });
        }
    }

    private static final class FakeResponse implements HttpResponse<Flow.Publisher<List<ByteBuffer>>> {
        private final Flow.Publisher<List<ByteBuffer>> body;

        FakeResponse(Flow.Publisher<List<ByteBuffer>> body) {
            this.body = body;
        }

        @Override public int statusCode() { return 200; }
        @Override public HttpRequest request() { return HttpRequest.newBuilder(uri()).build(); }
        @Override public Optional<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
        @Override public Flow.Publisher<List<ByteBuffer>> body() { return body; }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return URI.create("http://127.0.0.1/events"); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    private static final class Listener implements Flow.Subscriber<String> {
        /** Completed by onSubscribe, which the publisher may call on another thread. */
        private final CompletableFuture<Flow.Subscription> subscribed = new CompletableFuture<>();

        @Override
        public void onSubscribe(Flow.Subscription s) {
            s.request(Long.MAX_VALUE);
            subscribed.complete(s);
        }

        /** The subscription, once onSubscribe ran. */
        Flow.Subscription subscription() {
            return subscribed.orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        }

        @Override public void onNext(String item) { /* no event is sent */ }
        @Override public void onError(Throwable throwable) { /* not under test */ }
        @Override public void onComplete() { /* not under test */ }
    }

    private static SseEventPublisher<String> publisher(CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> response,
            AtomicInteger responseHookCalls) {
        return new SseEventPublisher<>(() -> response, raw -> null, event -> null,
                r -> {
                    responseHookCalls.incrementAndGet();
                    return r.statusCode();
                },
                failure -> { /* not under test */ });
    }

    /** Reactive Streams §1.9: a null subscriber is refused with a NullPointerException, and nothing is started. */
    @Test
    void aNullSubscriberIsRefused() {
        SseEventPublisher<String> publisher = publisher(new CompletableFuture<>(), new AtomicInteger());

        assertThrows(NullPointerException.class, () -> publisher.subscribe(null));
    }

    @Test
    void cancellingBeforeTheResponseArrivesReleasesTheExchangeWithoutReadingIt() {
        CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> response = new CompletableFuture<>();
        AtomicInteger hookCalls = new AtomicInteger();
        Listener listener = new Listener();
        publisher(response, hookCalls).subscribe(listener);

        listener.subscription().cancel();
        RecordingBody body = new RecordingBody(() -> { });
        response.complete(new FakeResponse(body));

        assertTrue(body.cancelled.get(), "the response that comes after the cancel is cancelled, not read");
        assertEquals(1, body.subscribed.get());
        assertEquals(0, hookCalls.get(), "the response filters do not run for a stream nobody listens to");
    }

    @Test
    void theExchangeStaysOpenWhileAnotherSubscriberListens() {
        CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> response = new CompletableFuture<>();
        SseEventPublisher<String> publisher = publisher(response, new AtomicInteger());
        Listener first = new Listener();
        Listener second = new Listener();
        publisher.subscribe(first);
        publisher.subscribe(second);
        RecordingBody body = new RecordingBody(() -> { });
        response.complete(new FakeResponse(body));

        first.subscription().cancel();
        assertFalse(body.cancelled.get(), "one subscriber left: the exchange is still read");

        first.subscription().cancel();
        assertFalse(body.cancelled.get(), "cancelling twice counts once");

        second.subscription().cancel();
        assertTrue(body.cancelled.get(), "the last subscriber to cancel releases the exchange");
    }

    @Test
    void cancellingWhileTheResponseBodyIsBeingOpenedCancelsTheBody() {
        CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> response = new CompletableFuture<>();
        Listener listener = new Listener();
        // The subscriber cancels after the response was accepted and before the body hands its subscription over.
        RecordingBody body = new RecordingBody(() -> listener.subscription().cancel());
        publisher(response, new AtomicInteger()).subscribe(listener);

        response.complete(new FakeResponse(body));

        assertTrue(body.cancelled.get(), "a body that opens after the last cancel is cancelled at once");
    }
}
