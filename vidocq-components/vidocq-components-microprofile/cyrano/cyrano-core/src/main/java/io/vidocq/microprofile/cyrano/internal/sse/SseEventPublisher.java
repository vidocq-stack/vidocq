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

import io.vidocq.microprofile.cyrano.internal.CyranoLightResponse;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.sse.InboundSseEvent;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * {@link Flow.Publisher} of mapped SSE events backed by a single
 * {@link SubmissionPublisher} — MP Rest Client 4.0 §10 (reactive Publisher
 * return types). {@code SubmissionPublisher} provides the Reactive Streams
 * conformance (backpressure, demand bookkeeping, terminal signal rules); this
 * class only feeds it from the HTTP response body.
 *
 * <p>The HTTP request is triggered lazily on the FIRST subscription — one
 * publisher instance equals one connection; later subscribers simply join the
 * shared {@code SubmissionPublisher}. The response body is consumed with an
 * explicit demand of one buffer list at a time; {@code submit(...)} blocks
 * when a subscriber saturates its buffer, which throttles the upstream reads
 * — blocking is fine, all callbacks run on virtual threads.</p>
 *
 * <p>Mapping from {@link InboundSseEvent} to the element type happens BEFORE
 * submission (single {@code SubmissionPublisher} stage, no intermediate
 * processor): a mapper returning {@code null} (e.g. comment-only event mapped
 * to its data) drops the event.</p>
 *
 * <p>No {@code synchronized}, no {@code ThreadLocal} — the only shared state
 * is an {@link AtomicBoolean} start latch; decoding state is confined to the
 * single-threaded body subscriber (HttpClient serializes its callbacks).</p>
 *
 * @param <T> published element type
 */
public final class SseEventPublisher<T> implements Flow.Publisher<T> {

    /**
     * The events a stream holds for a subscriber that has not taken them, before it stops reading from the server:
     * {@code 16}, so that a stream holds at most 16 times the maximum event size, not 256 times.
     */
    static final int BUFFERED_EVENTS = 16;

    private final SubmissionPublisher<T> delegate;
    private final Supplier<CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>>> connection;
    private final Function<SseEventParser.SseEventData, InboundSseEvent> eventFactory;
    private final Function<InboundSseEvent, T> mapper;
    private final ToIntFunction<HttpResponse<?>> onResponse;
    private final Consumer<Throwable> onFailure;
    private final AtomicBoolean started = new AtomicBoolean();
    private final int maxEventChars;

    public SseEventPublisher(
            Supplier<CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>>> connection,
            Function<SseEventParser.SseEventData, InboundSseEvent> eventFactory,
            Function<InboundSseEvent, T> mapper) {
        this(connection, eventFactory, mapper, HttpResponse::statusCode, failure -> { /* nobody to tell */ });
    }

    /**
     * @param onResponse runs once the response headers arrive, before the body is read (the client response
     *                   filters), and returns the status the stream goes on with: 400 and above fail it; what it
     *                   throws fails the stream
     * @param onFailure  receives the cause of a connection that fails before any response, before the stream fails
     */
    public SseEventPublisher(
            Supplier<CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>>> connection,
            Function<SseEventParser.SseEventData, InboundSseEvent> eventFactory,
            Function<InboundSseEvent, T> mapper,
            ToIntFunction<HttpResponse<?>> onResponse,
            Consumer<Throwable> onFailure) {
        this(connection, eventFactory, mapper, onResponse, onFailure, SseEventParser.DEFAULT_MAX_EVENT_CHARS);
    }

    /**
     * @param maxEventChars the maximum number of characters of one event: an event that grows past it fails the
     *                      stream with a {@link jakarta.ws.rs.ProcessingException} and cancels the HTTP exchange
     * @see #SseEventPublisher(Supplier, Function, Function, ToIntFunction, Consumer)
     */
    public SseEventPublisher(
            Supplier<CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>>> connection,
            Function<SseEventParser.SseEventData, InboundSseEvent> eventFactory,
            Function<InboundSseEvent, T> mapper,
            ToIntFunction<HttpResponse<?>> onResponse,
            Consumer<Throwable> onFailure,
            int maxEventChars) {
        if (maxEventChars <= 0) {
            throw new IllegalArgumentException("The maximum size of an event must be positive: " + maxEventChars);
        }
        this.maxEventChars = maxEventChars;
        //Virtual-thread executor: SubmissionPublisher delivery tasks are cheap,
        //possibly blocking (subscriber code) — one virtual thread per task.
        this.delegate = new SubmissionPublisher<>(
                Executors.newVirtualThreadPerTaskExecutor(), BUFFERED_EVENTS);
        this.connection = connection;
        this.eventFactory = eventFactory;
        this.mapper = mapper;
        this.onResponse = onResponse;
        this.onFailure = onFailure;
    }

    @Override
    public void subscribe(Flow.Subscriber<? super T> subscriber) {
        // Reactive Streams §1.9: refused before it is wrapped, counted or connected
        Objects.requireNonNull(subscriber, "subscriber");
        subscribers.incrementAndGet();
        delegate.subscribe(new Tracked<>(subscriber));
        if (started.compareAndSet(false, true)) {
            connect();
        }
    }

    /** The subscribers that have not cancelled: the last to go releases the HTTP exchange, whatever the server sends. */
    private final AtomicInteger subscribers = new AtomicInteger();
    /** Set when the last subscriber cancelled: the exchange is not read any more. */
    private volatile boolean released;
    /** The subscription to the response body, once it is open. */
    private final AtomicReference<Flow.Subscription> upstream = new AtomicReference<>();

    /** A subscriber whose cancellation is noticed at once, not when the next buffer of the body arrives. */
    private final class Tracked<E> implements Flow.Subscriber<E> {
        private final Flow.Subscriber<? super E> downstream;

        Tracked(Flow.Subscriber<? super E> downstream) {
            this.downstream = downstream;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            downstream.onSubscribe(new Flow.Subscription() {
                private final AtomicBoolean cancelled = new AtomicBoolean();

                @Override public void request(long n) { subscription.request(n); }

                @Override
                public void cancel() {
                    subscription.cancel();
                    if (cancelled.compareAndSet(false, true)) subscriberCancelled();
                }
            });
        }

        private void subscriberCancelled() {
            if (subscribers.decrementAndGet() != 0) return;
            released = true;
            Flow.Subscription body = upstream.get();
            if (body != null) body.cancel();
            delegate.close();
        }

        @Override public void onNext(E item) { downstream.onNext(item); }
        @Override public void onError(Throwable throwable) { downstream.onError(throwable); }
        @Override public void onComplete() { downstream.onComplete(); }
    }

    // The future whenComplete returns is dropped on purpose: the callback handles every outcome of the connection.
    @SuppressWarnings("FutureReturnValueIgnored")
    private void connect() {
        connection.get().whenComplete((response, failure) -> {
            try {
                if (failure != null) {
                    failBeforeResponse(unwrap(failure));
                } else {
                    open(response);
                }
            } catch (RuntimeException e) {
                //whenComplete swallows callback exceptions — fail the stream instead.
                delegate.closeExceptionally(e);
            }
        });
    }

    /** Tells {@code onFailure}, then fails the stream, even when {@code onFailure} throws. */
    private void failBeforeResponse(Throwable cause) {
        try {
            onFailure.accept(cause);
        } finally {
            delegate.closeExceptionally(asProcessingException(cause));
        }
    }

    private void open(HttpResponse<Flow.Publisher<List<ByteBuffer>>> response) {
        if (released) {
            // Every subscriber cancelled before the response came: it is not read.
            response.body().subscribe(new CancellingSubscriber());
            return;
        }
        int status = statusAfterResponseHook(response);
        if (status >= 400) {
            //Release the connection, then fail the stream (spec §8 default
            //mapping). CyranoLightResponse: no RuntimeDelegate needed.
            response.body().subscribe(new CancellingSubscriber());
            delegate.closeExceptionally(new WebApplicationException(
                    "HTTP " + status, CyranoLightResponse.ofStatus(status)));
            return;
        }
        response.body().subscribe(new EventStreamSubscriber());
    }

    /** Runs {@code onResponse}; when it throws, the exchange is released before the stream fails. */
    private int statusAfterResponseHook(HttpResponse<Flow.Publisher<List<ByteBuffer>>> response) {
        try {
            return onResponse.applyAsInt(response);
        } catch (RuntimeException e) {
            response.body().subscribe(new CancellingSubscriber());
            throw e;
        }
    }

    private static Throwable unwrap(Throwable failure) {
        return failure instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : failure;
    }

    private static Throwable asProcessingException(Throwable cause) {
        return cause instanceof ProcessingException ? cause : new ProcessingException(cause);
    }

    /** Subscribes only to cancel — drains nothing, releases the HTTP exchange. */
    private static final class CancellingSubscriber implements Flow.Subscriber<List<ByteBuffer>> {
        @Override public void onSubscribe(Flow.Subscription subscription) { subscription.cancel(); }
        @Override public void onNext(List<ByteBuffer> item) { /* cancelled on subscribe: no item is delivered */ }
        @Override public void onError(Throwable throwable) { /* the exchange is being discarded: nothing to report */ }
        @Override public void onComplete() { /* the exchange is being discarded: nothing to finish */ }
    }

    /**
     * Consumes the response body one buffer list at a time, decodes UTF-8
     * across buffer boundaries, feeds the SSE parser and submits mapped
     * events. Single-threaded: the JDK HttpClient serializes subscriber
     * callbacks, so no state here needs synchronization.
     */
    private final class EventStreamSubscriber implements Flow.Subscriber<List<ByteBuffer>> {

        private final SseEventParser parser = new SseEventParser(maxEventChars);
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        /** Undecoded trailing bytes of the previous buffer (split UTF-8 sequence). */
        private ByteBuffer pendingBytes;
        private Flow.Subscription subscription;

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            upstream.set(subscription);
            if (released) {
                subscription.cancel();
                return;
            }
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            try {
                for (ByteBuffer buffer : buffers) {
                    CharBuffer chars = decode(buffer);
                    for (SseEventParser.SseEventData raw : parser.feed(chars)) {
                        T mapped = mapper.apply(eventFactory.apply(raw));
                        if (mapped != null) {
                            //Blocks on subscriber-buffer saturation → natural
                            //backpressure toward the HTTP connection.
                            delegate.submit(mapped);
                        }
                    }
                }
                if (delegate.getNumberOfSubscribers() == 0) {
                    //Every subscriber cancelled: stop reading, release resources.
                    subscription.cancel();
                    delegate.close();
                    return;
                }
                subscription.request(1);
            } catch (RuntimeException e) {
                subscription.cancel();
                delegate.closeExceptionally(e);
            }
        }

        private CharBuffer decode(ByteBuffer buffer) {
            ByteBuffer input;
            if (pendingBytes != null) {
                input = ByteBuffer.allocate(pendingBytes.remaining() + buffer.remaining());
                input.put(pendingBytes).put(buffer).flip();
            } else {
                input = buffer;
            }
            CharBuffer out = CharBuffer.allocate(input.remaining() + 1);
            decoder.decode(input, out, false);
            if (input.hasRemaining()) {
                //Incomplete multi-byte sequence at the end — carry it over.
                pendingBytes = ByteBuffer.allocate(input.remaining()).put(input).flip();
            } else {
                pendingBytes = null;
            }
            return out.flip();
        }

        @Override
        public void onError(Throwable throwable) {
            //SSE semantics: a dropped connection ENDS the stream (the protocol
            //delegates reconnection to the client, which Cyrano does not do
            //implicitly) — I/O failures map to onComplete, like Jersey's
            //EventInput. Anything else is a genuine error.
            Throwable cause = throwable instanceof CompletionException ce && ce.getCause() != null
                    ? ce.getCause() : throwable;
            if (cause instanceof IOException) {
                delegate.close();
            } else {
                delegate.closeExceptionally(cause);
            }
        }

        @Override
        public void onComplete() {
            //Per WHATWG, an event left incomplete at EOF is NOT dispatched —
            //the parser only emits on blank lines, nothing to flush here.
            delegate.close();
        }
    }
}
