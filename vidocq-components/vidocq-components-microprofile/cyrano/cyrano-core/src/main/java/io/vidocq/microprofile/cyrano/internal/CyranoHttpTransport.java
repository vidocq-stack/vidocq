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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.time.Duration;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;

import io.vidocq.microprofile.cyrano.internal.sse.SseEventParser;

/**
 * Cyrano HTTP Transport — uses {@link HttpClient} from the JDK with a
 * {@code VirtualThreadPerTaskExecutor}. Zero external network dependency.
 *
 * <p>Spec MicroProfile Rest Client 4.0 §4 (invocation) — the implementation chooses
 * its transport freely, here {@code java.net.http}.</p>
 *
 * <p>Thread-safe: {@link HttpClient} is documented as thread-safe. No
 * {@code synchronized}, no {@code ThreadLocal} — virtual-thread-friendly.</p>
 *
 * <p>What a response may hold in memory is bounded: a body read whole, at most
 * {@link #DEFAULT_MAX_RESPONSE_BODY_BYTES} bytes unless the client property
 * {@value #MAX_RESPONSE_BODY_BYTES_PROPERTY} sets another maximum, and one event of an event stream, at most
 * {@link SseEventParser#DEFAULT_MAX_EVENT_CHARS} characters unless {@value #MAX_SSE_EVENT_CHARS_PROPERTY} does.
 * Both properties take a positive number, or its text, through {@code RestClientBuilder.property}.</p>
 *
 * <p>The JDK client never follows a redirection itself: with {@code followRedirects}, the transport does, and
 * {@link CyranoRedirects} says how.</p>
 *
 * <p>Not final so that tests can stand in a transport that answers without a network (internal package, not
 * exported).</p>
 */
public class CyranoHttpTransport implements AutoCloseable {

    /** The client property that sets the maximum number of bytes of a response body read whole. */
    public static final String MAX_RESPONSE_BODY_BYTES_PROPERTY = "io.vidocq.cyrano.max-response-body-bytes";

    /** The maximum number of bytes of a response body when the client sets none: 16 MiB. */
    public static final long DEFAULT_MAX_RESPONSE_BODY_BYTES = 16L * 1024 * 1024;

    /** The client property that sets the maximum number of characters of one event of an event stream. */
    public static final String MAX_SSE_EVENT_CHARS_PROPERTY = SseEventParser.MAX_EVENT_CHARS_PROPERTY;

    private final HttpClient client;
    private final CyranoTimeouts timeouts;
    private final WatchedExchange.Timer timer;
    private final long maxResponseBodyBytes;
    private final int maxSseEventChars;
    private final CyranoRedirects redirects;

    public CyranoHttpTransport() {
        this(new CyranoClientConfiguration());
    }

    /** How long a client waits for a connection when it is given no connect timeout: 30 seconds. */
    static final long DEFAULT_CONNECT_TIMEOUT_MS = 30_000L;

    /** The waits of a call after the connection, for a test. */
    CyranoTimeouts timeouts() {
        return timeouts;
    }

    /** The connect timeout of the transport, for a test; empty for no limit. */
    java.util.Optional<Duration> connectTimeout() {
        return client.connectTimeout();
    }

    /**
     * @throws IllegalArgumentException if a maximum property of the configuration is not a positive number, or a
     *                                  redirection setting is not a boolean
     */
    public CyranoHttpTransport(CyranoClientConfiguration configuration) {
        this.maxResponseBodyBytes = maximum(configuration, MAX_RESPONSE_BODY_BYTES_PROPERTY,
                DEFAULT_MAX_RESPONSE_BODY_BYTES, Long.MAX_VALUE);
        this.maxSseEventChars = (int) maximum(configuration, MAX_SSE_EVENT_CHARS_PROPERTY,
                SseEventParser.DEFAULT_MAX_EVENT_CHARS, Integer.MAX_VALUE);
        var executor = configuration.getExecutorService() != null
                ? configuration.getExecutorService()
                : Executors.newVirtualThreadPerTaskExecutor();
        this.redirects = CyranoRedirects.of(configuration);
        // Redirections are followed by CyranoRedirects, never by the JDK client.
        HttpClient.Builder builder = HttpClient.newBuilder()
                .executor(executor)
                .version(HttpClient.Version.HTTP_2)
                .followRedirects(HttpClient.Redirect.NEVER);
        // Not given (negative): the default; 0 is the explicit way to ask for no limit (MP Rest Client 4.0).
        long connectTimeoutMs = configuration.getConnectTimeoutMs() < 0
                ? DEFAULT_CONNECT_TIMEOUT_MS : configuration.getConnectTimeoutMs();
        if (connectTimeoutMs > 0) {
            builder.connectTimeout(Duration.ofMillis(connectTimeoutMs));
        }
        if (configuration.getProxyHost() != null) {
            builder.proxy(ProxySelector.of(new InetSocketAddress(
                    configuration.getProxyHost(), configuration.getProxyPort())));
        }
        // SSL options (spec §5.6): trustStore / keyStore / sslContext /
        // hostnameVerifier — see CyranoSslSupport for the verifier handling.
        var sslSetup = CyranoSslSupport.build(configuration);
        if (sslSetup != null) {
            builder.sslContext(sslSetup.context());
            if (sslSetup.parameters() != null) {
                builder.sslParameters(sslSetup.parameters());
            }
        }
        this.client = builder.build();
        this.timeouts = CyranoTimeouts.of(configuration);
        this.timer = WatchedExchange.JVM_TIMER;
    }

    /** Test constructor — allows injecting a preconfigured client. */
    CyranoHttpTransport(HttpClient client) {
        this(client, CyranoTimeouts.NONE, WatchedExchange.JVM_TIMER);
    }

    /** Test constructor — a preconfigured client, a read timeout and what measures it; {@code null}: none. */
    CyranoHttpTransport(HttpClient client, Duration readTimeout, WatchedExchange.Timer timer) {
        this(client, readTimeout == null ? CyranoTimeouts.NONE : CyranoTimeouts.silence(readTimeout.toMillis()), timer);
    }

    /** Test constructor — a preconfigured client, the waits of the call and what measures them. */
    CyranoHttpTransport(HttpClient client, CyranoTimeouts timeouts, WatchedExchange.Timer timer) {
        this(client, timeouts, timer, CyranoRedirects.NONE);
    }

    /** Test constructor — the waits of the call, what measures them, and how the redirections are followed. */
    CyranoHttpTransport(HttpClient client, CyranoTimeouts timeouts, WatchedExchange.Timer timer,
                        CyranoRedirects redirects) {
        this.client = client;
        this.timeouts = timeouts;
        this.timer = timer;
        this.maxResponseBodyBytes = DEFAULT_MAX_RESPONSE_BODY_BYTES;
        this.maxSseEventChars = SseEventParser.DEFAULT_MAX_EVENT_CHARS;
        this.redirects = redirects;
    }

    /** How the JDK client follows redirections, for a test: it never does. */
    HttpClient.Redirect jdkRedirectPolicy() {
        return client.followRedirects();
    }

    /** A positive maximum read from a client property, the default when it is absent. */
    private static long maximum(CyranoClientConfiguration configuration, String name, long defaultValue,
                                long ceiling) {
        Object value = configuration.getProperty(name);
        if (value == null) {
            return defaultValue;
        }
        long parsed;
        try {
            parsed = switch (value) {
                case Byte _, Short _, Integer _, Long _ -> ((Number) value).longValue();
                case CharSequence text -> Long.parseLong(text.toString().strip());
                default -> -1L;
            };
        } catch (NumberFormatException _) {
            parsed = -1L;
        }
        if (parsed <= 0 || parsed > ceiling) {
            throw new IllegalArgumentException("The client property " + name + " must be a positive whole number"
                    + " no greater than " + ceiling + ": " + value);
        }
        return parsed;
    }

    /** The maximum number of bytes of a response body read whole. */
    public long maxResponseBodyBytes() {
        return maxResponseBodyBytes;
    }

    /** The maximum number of characters of one event of an event stream. */
    public int maxSseEventChars() {
        return maxSseEventChars;
    }

    /**
     * Synchronous send — blocks the current virtual thread. A body longer than {@link #maxResponseBodyBytes()}
     * fails the call with an {@link IOException}.
     */
    public HttpResponse<String> send(HttpRequest req) throws IOException, InterruptedException {
        return send(req, Set.of());
    }

    /**
     * Synchronous send, following the redirections of the client.
     *
     * @param propagated the lower-case names of the headers taken from the inbound request, which a redirection to
     *                   another origin does not carry
     */
    public HttpResponse<String> send(HttpRequest req, Set<String> propagated) throws IOException, InterruptedException {
        return send(req, new BoundedStringBody(maxResponseBodyBytes), propagated);
    }

    <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> body)
            throws IOException, InterruptedException {
        return send(req, body, Set.of());
    }

    <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> body, Set<String> propagated)
            throws IOException, InterruptedException {
        // One start for the whole call: a redirection restarts the waits of a hop, not the call timeout.
        long callStart = timer.nanoTime();
        HttpRequest sent = req;
        for (int followed = 0; ; followed++) {
            HttpResponse<T> response = exchange(sent, redirects.follows() ? redirects.guard(sent, body) : body,
                    callStart);
            HttpRequest next = redirects.followUp(sent, response, followed, propagated);
            if (next == null) {
                return response;
            }
            sent = next;
        }
    }

    private <T> HttpResponse<T> exchange(HttpRequest req, HttpResponse.BodyHandler<T> body, long callStart)
            throws IOException, InterruptedException {
        if (!timeouts.bounded()) {
            return client.send(req, body);
        }
        return new WatchedExchange<>(client, req, body, timeouts, timer, callStart).await();
    }

    /**
     * Asynchronous send — for {@link java.util.concurrent.CompletionStage} return types. A body longer than
     * {@link #maxResponseBodyBytes()} fails the future with an {@link IOException}.
     */
    public CompletableFuture<HttpResponse<String>> sendAsync(HttpRequest req) {
        return sendAsync(req, Set.of());
    }

    /** Asynchronous send, following the redirections of the client: see {@link #send(HttpRequest, Set)}. */
    public CompletableFuture<HttpResponse<String>> sendAsync(HttpRequest req, Set<String> propagated) {
        return sendAsync(req, new BoundedStringBody(maxResponseBodyBytes), propagated);
    }

    <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest req, HttpResponse.BodyHandler<T> body) {
        return sendAsync(req, body, Set.of());
    }

    <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest req, HttpResponse.BodyHandler<T> body,
                                                     Set<String> propagated) {
        long callStart = timer.nanoTime();
        if (!redirects.follows()) {
            return exchangeAsync(req, body, callStart);
        }
        Chain<T> chain = new Chain<>(body, propagated, client.executor().orElse(Runnable::run), callStart);
        chain.hop(req, 0);
        return chain;
    }

    private <T> CompletableFuture<HttpResponse<T>> exchangeAsync(HttpRequest req, HttpResponse.BodyHandler<T> body,
                                                                 long callStart) {
        return !timeouts.bounded()
                ? client.sendAsync(req, body)
                : new WatchedExchange<>(client, req, body, timeouts, timer, callStart).response();
    }

    /**
     * The future of a call that follows redirections: it completes with the answer of the last hop, and cancelling
     * it cancels the exchange in progress. What follows an answer runs on the executor of the client, as the address
     * of a redirection may have to be resolved.
     */
    private final class Chain<T> extends CompletableFuture<HttpResponse<T>> {
        private final HttpResponse.BodyHandler<T> body;
        private final Set<String> propagated;
        private final Executor executor;
        private final long callStart;
        private volatile CompletableFuture<?> current;

        Chain(HttpResponse.BodyHandler<T> body, Set<String> propagated, Executor executor, long callStart) {
            this.body = body;
            this.propagated = propagated;
            this.executor = executor;
            this.callStart = callStart;
        }

        // The stage whenCompleteAsync returns is not needed: this chain completes itself, and its failure goes to it.
        @SuppressWarnings("FutureReturnValueIgnored")
        void hop(HttpRequest sent, int followed) {
            CompletableFuture<HttpResponse<T>> exchange = exchangeAsync(sent, redirects.guard(sent, body), callStart);
            current = exchange;
            exchange.whenCompleteAsync((response, failure) -> {
                if (failure != null) {
                    completeExceptionally(failure);
                    return;
                }
                try {
                    HttpRequest next = redirects.followUp(sent, response, followed, propagated);
                    if (next == null) {
                        complete(response);
                    } else {
                        hop(next, followed + 1);
                    }
                } catch (IOException | RuntimeException e) {
                    completeExceptionally(e);
                }
            }, executor);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            // Cancelled first: the cancelled exchange completes this future with its failure, on another thread.
            boolean cancelled = super.cancel(mayInterruptIfRunning);
            CompletableFuture<?> exchange = current;
            if (exchange != null) {
                exchange.cancel(mayInterruptIfRunning);
            }
            return cancelled;
        }
    }

    /**
     * Streaming send for Server-Sent Events (MP Rest Client 4.0 §10) — the
     * returned future completes as soon as the response headers arrive (so the
     * status can be checked before consuming), and the body is exposed as a
     * {@link Flow.Publisher} of byte buffers that the SSE layer subscribes to.
     * Runs on the client's virtual-thread executor like every other send. The read timeout ends with the headers: the
     * server of an event stream may be silent for as long as it has nothing to say.
     */
    public CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> sendForSse(HttpRequest req) {
        return sendForSse(req, Set.of());
    }

    /** Streaming send that follows the redirections of the client: see {@link #send(HttpRequest, Set)}. */
    public CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> sendForSse(HttpRequest req,
                                                                                         Set<String> propagated) {
        return sendAsync(req, HttpResponse.BodyHandlers.ofPublisher(), propagated);
    }

    /**
     * Ends the {@link HttpClient}, its selector thread and its connections, once the calls in progress have ended. Does
     * not wait for them, as {@link HttpClient#close()} does: a client may be closed by the callback of one of its
     * calls, or while an event stream is open. The executor of the application keeps running.
     */
    @Override
    public void close() {
        client.shutdown();
    }
}
