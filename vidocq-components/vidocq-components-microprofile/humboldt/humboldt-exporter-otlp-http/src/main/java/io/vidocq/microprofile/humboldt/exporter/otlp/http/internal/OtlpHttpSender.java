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

import io.vidocq.microprofile.humboldt.sdk.common.Clock;
import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.common.ExportContext;
import io.vidocq.microprofile.humboldt.sdk.common.FailureLog;
import io.vidocq.microprofile.humboldt.sdk.common.LogText;
import io.vidocq.microprofile.humboldt.sdk.common.Releasable;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared OTLP/HTTP sender for the 3 OTLP exporters (traces / metrics / logs).
 *
 * <p>Encapsulates {@link HttpClient} + endpoint + headers + timeouts + bounded
 * exponential retry. The signal-specific exporters (span/metric/log) delegate here
 * to send an already-encoded payload, OTLP/JSON or protobuf, with the {@code Content-Type} the builder set.</p>
 *
 * <p>Async: each {@link #send(byte[])} launches a virtual thread that executes
 * the HTTP request + retry. Returns a {@link CompletableResultCode} that completes
 * at the end (success / definitive failure after {@code maxRetries}). At most
 * {@link Builder#setMaxConcurrentExports} of them run at once: past that, while the collector does not answer, a
 * batch is dropped at once and counted ({@link InFlightExports}).</p>
 *
 * <p>Each attempt, the collector's answer included, lasts no longer than the request timeout, and keeps at most the
 * first {@value ResponsePrefix#ERROR_BODY_LIMIT} bytes of an error body; the body of a success is discarded.</p>
 *
 * <p>The threads of an export run under {@link ExportContext}: what they and the client log is not exported. Each
 * attempt is logged at {@code DEBUG}; a batch lost for good is a warning, at a bounded rate ({@link FailureLog}).</p>
 *
 * <p>{@link Releasable}: the client keeps its connections to the collector in a pool, which a CRaC checkpoint
 * refuses; {@link #release()} closes the client once what was sent is answered, {@link #reopen()} builds another.</p>
 */
public final class OtlpHttpSender implements Releasable {

    private static final Logger LOG = System.getLogger(OtlpHttpSender.class.getName());

    private final URI endpoint;
    private final Map<String, String> headers;
    private final Duration requestTimeout;
    private final Duration connectTimeout;
    private final int maxRetries;
    /** Empty while released: an export then fails at once. */
    private final AtomicReference<HttpClient> client = new AtomicReference<>();
    private final String signalLabel;
    private final String contentType;
    private final FailureLog failures;
    /** The requests sent and not answered yet, bounded. */
    private final InFlightExports inFlight;

    private OtlpHttpSender(Builder b) {
        this.endpoint = b.endpoint;
        this.headers = Map.copyOf(b.headers);
        this.requestTimeout = b.requestTimeout;
        this.connectTimeout = b.connectTimeout;
        this.maxRetries = b.maxRetries;
        this.signalLabel = b.signalLabel;
        this.contentType = b.contentType;
        this.failures = new FailureLog(LOG, b.logClock);
        this.inFlight = new InFlightExports(b.maxConcurrentExports, new FailureLog(LOG, b.logClock));
        this.client.set(newClient());
    }

    private HttpClient newClient() {
        return HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .executor(clientExecutor())
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /** The threads the client works on: what it logs there belongs to the export. */
    static Executor clientExecutor() {
        return task -> Thread.startVirtualThread(ExportContext.wrap(task));
    }

    /**
     * Waits for the requests in flight (each within its request timeout and retries), then closes the client: its
     * pooled connections and its selector go with it. A request still running after that wait is cut.
     */
    @Override
    public synchronized void release() {
        HttpClient current = client.get();
        if (current == null) {
            return;
        }
        long waitMillis = requestTimeout.toMillis() * (maxRetries + 1L) + 5_000L;
        flush().join(waitMillis, TimeUnit.MILLISECONDS);
        client.set(null);
        current.shutdown();
        try {
            if (!current.awaitTermination(Duration.ofSeconds(5))) {
                current.shutdownNow();
            }
        } catch (InterruptedException _) {
            current.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized void reopen() {
        if (client.get() == null) {
            client.set(newClient());
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * @param body already-encoded OTLP payload, in the encoding of the builder's {@code Content-Type}
     * @return an asynchronous result — success if status 2xx (possibly after retry).
     */
    public CompletableResultCode send(byte[] body) {
        HttpRequest req;
        try {
            HttpRequest.Builder reqB = HttpRequest.newBuilder(endpoint)
                    .timeout(requestTimeout)
                    .header("Content-Type", contentType)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            headers.forEach(reqB::header);
            req = reqB.build();
        } catch (IllegalArgumentException _) {
            // The client's message quotes the name or the value it refuses, which may be a credential.
            failures.failed(() -> exportTo(signalLabel, endpoint)
                    + " failed, its data is dropped: the HTTP client refuses a configured header");
            return CompletableResultCode.ofFailure();
        }

        return inFlight.start(() -> exportTo(signalLabel, endpoint), result -> sendWithRetry(req, result, 0));
    }

    /**
     * Completes once every request sent so far is answered (or has failed for good): the exporters' {@code flush} and
     * {@code shutdown} return it, so that their success means the data reached the collector (BUG-20261029-04).
     */
    public CompletableResultCode flush() {
        return inFlight.flush();
    }

    /** How many batches were dropped because {@link Builder#setMaxConcurrentExports} exports were still running. */
    public long droppedBatches() {
        return inFlight.dropped();
    }

    private void sendWithRetry(HttpRequest req, CompletableResultCode result, int attempt) {
        HttpClient current = client.get();
        if (current == null) {
            LOG.log(Level.WARNING, "OTLP {0} exporter released for a checkpoint: the batch is dropped", signalLabel);
            result.fail();
            return;
        }
        try {
            Answer resp = exchange(current, req);
            int sc = resp.statusCode();
            if (sc >= 200 && sc < 300) {
                failures.recovered(() -> exportTo(signalLabel, endpoint) + " works again");
                result.succeed();
                return;
            }
            if (sc >= 500 && attempt < maxRetries) {
                long backoffMs = computeBackoffMillis(attempt);
                LOG.log(Level.DEBUG,
                        "OTLP {0} HTTP {1} (attempt {2}/{3}) - retry in {4}ms",
                        signalLabel, sc, attempt + 1, maxRetries, backoffMs);
                Thread.sleep(backoffMs);
                sendWithRetry(req, result, attempt + 1);
                return;
            }
            failures.failed(() -> exportTo(signalLabel, endpoint) + " failed, its data is dropped: HTTP " + sc + " "
                    + loggable(resp.body()));
            result.fail();
        } catch (Exception e) {
            // The text of the exception may quote what the collector sent (an invalid status line, a header).
            String failure = loggable(e.toString());
            if (attempt < maxRetries) {
                long backoffMs = computeBackoffMillis(attempt);
                LOG.log(Level.DEBUG,
                        "OTLP {0} send failed (attempt {1}/{2}): {3} — retrying in {4}ms",
                        signalLabel, attempt + 1, maxRetries, failure, backoffMs);
                try {
                    Thread.sleep(backoffMs);
                    sendWithRetry(req, result, attempt + 1);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    result.fail();
                }
                return;
            }
            LOG.log(Level.DEBUG, "OTLP {0} send permanently failed: {1}", signalLabel, failure);
            failures.failed(() -> exportTo(signalLabel, endpoint) + " failed, its data is dropped: " + failure);
            result.fail();
        }
    }

    /** The status of an answer, and the start of its body: only kept for an error, whose message shows it. */
    private record Answer(int statusCode, String body) {
    }

    /**
     * One attempt, bounded as a whole by the request timeout: the client's own timeout stops once the status line and
     * headers are in, and a collector could then send its body for ever. Past that deadline the attempt is cut; an
     * answer whose status came in stands, with the part of its body read so far.
     */
    private Answer exchange(HttpClient current, HttpRequest req) throws IOException, InterruptedException {
        AtomicReference<ResponsePrefix> reading = new AtomicReference<>();
        CompletableFuture<HttpResponse<String>> pending = current.sendAsync(req, info -> {
            ResponsePrefix prefix = ResponsePrefix.forStatus(info.statusCode());
            reading.set(prefix);
            return prefix;
        });
        try {
            HttpResponse<String> response = pending.get(requestTimeout.toNanos(), TimeUnit.NANOSECONDS);
            return new Answer(response.statusCode(), response.body());
        } catch (TimeoutException _) {
            ResponsePrefix started = reading.get();
            if (started == null) {
                throw new HttpTimeoutException("no answer within " + requestTimeout.toMillis() + " ms");
            }
            return new Answer(started.statusCode(), started.text());
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof Error error) throw error;
            throw new IOException(cause);
        } finally {
            pending.cancel(true);
        }
    }

    /**
     * Reads a response body without keeping more than a bound of it. The body of a success is discarded; that of an
     * error keeps its first {@value #ERROR_BODY_LIMIT} bytes, for the warning. Past its bound (those bytes, or
     * {@value #DISCARDED_BODY_LIMIT} bytes of a success) the body is not read any further: the connection is closed.
     */
    static final class ResponsePrefix implements HttpResponse.BodySubscriber<String> {

        /** How many bytes of an error body are kept. */
        static final int ERROR_BODY_LIMIT = 4096;
        /** How many bytes of a success body are read, and discarded, before the connection is closed. */
        static final long DISCARDED_BODY_LIMIT = 64L * 1024;

        private final int statusCode;
        private final int keep;
        private final long readLimit;
        private final byte[] kept;
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private int keptLength;
        private long read;
        private Flow.Subscription subscription;

        private ResponsePrefix(int statusCode, int keep, long readLimit) {
            this.statusCode = statusCode;
            this.keep = keep;
            this.readLimit = readLimit;
            this.kept = new byte[keep];
        }

        static ResponsePrefix forStatus(int statusCode) {
            return statusCode >= 200 && statusCode < 300
                    ? new ResponsePrefix(statusCode, 0, DISCARDED_BODY_LIMIT)
                    : new ResponsePrefix(statusCode, ERROR_BODY_LIMIT, ERROR_BODY_LIMIT);
        }

        int statusCode() {
            return statusCode;
        }

        /** What the body kept so far, as UTF-8 text. */
        synchronized String text() {
            return new String(kept, 0, keptLength, StandardCharsets.UTF_8);
        }

        @Override
        public CompletionStage<String> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            this.subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            boolean full;
            synchronized (this) {
                for (ByteBuffer buffer : buffers) {
                    int size = buffer.remaining();
                    int n = Math.min(size, keep - keptLength);
                    buffer.get(kept, keptLength, n);
                    keptLength += n;
                    read += size;
                }
                full = read > readLimit;
            }
            if (full) {
                subscription.cancel();
                result.complete(text());
            }
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            result.complete(text());
        }
    }

    /**
     * How a message names an export: {@code OTLP traces export to http://localhost:4318}, by the origin of the
     * endpoint only: its user information, path and query may hold a password or the token of an ingestion URL.
     */
    public static String exportTo(String signalLabel, URI endpoint) {
        return "OTLP " + signalLabel + " export to " + origin(endpoint);
    }

    /**
     * How a message names an endpoint (a refusal, the start of {@link #exportTo}): {@code scheme://host:port}, without
     * the user information, the path, the query and the fragment it may carry, which can hold a password or a token.
     */
    public static String origin(URI endpoint) {
        String port = endpoint.getPort() < 0 ? "" : ":" + endpoint.getPort();
        return endpoint.getScheme() + "://" + endpoint.getHost() + port;
    }

    /**
     * Parses a configured collector endpoint: an absolute {@code http} or {@code https} URL that names a host. A
     * refusal names neither the value nor a part of it: the URL may carry a password.
     *
     * @param url   the endpoint configured
     * @param label how a message names the endpoint, such as {@code OTLP/HTTP}
     * @throws IllegalArgumentException if {@code url} is not a URI, not an {@code http} or {@code https} URL, or names
     *                                  no host
     */
    public static URI parseEndpoint(String url, String label) {
        URI uri;
        try {
            uri = new URI(url.strip());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid " + label + " endpoint: not a URI (" + e.getReason()
                    + " at index " + e.getIndex() + ")");
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("Invalid " + label + " endpoint: not an http or https URL");
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("Invalid " + label + " endpoint: the URL names no host (a host name"
                    + " with '_' or a port that is not a number is not one)");
        }
        return uri;
    }

    /** How many characters of a text the collector sent a log message keeps. */
    static final int LOGGED_TEXT_LIMIT = 256;

    /**
     * A text the collector sent (a response body, a gRPC status message), made fit for a log line: its first
     * {@value #LOGGED_TEXT_LIMIT} characters, each control character and line separator escaped as in a Java string
     * literal (carriage return, line feed and tab by their letter, the others by their code), so that it cannot start
     * a line of its own or flood the log.
     *
     * @param text the text received, {@code null} included
     * @return the text to log
     */
    public static String loggable(String text) {
        if (text == null) return "null";
        int kept = Math.min(text.length(), LOGGED_TEXT_LIMIT);
        String escaped = LogText.escape(text.substring(0, kept));
        if (text.length() == kept) return escaped;
        return escaped + "... (" + (text.length() - kept) + " more characters)";
    }

    /** The headers the HTTP client sets itself and refuses from the application (as the JDK client does). */
    private static final Set<String> RESERVED_HEADERS = Set.of("connection", "content-length", "expect", "host", "upgrade");

    /** Refuses a header the HTTP client would refuse at each export, with a message that quotes no value. */
    static void checkHeader(String name, String value) {
        if (!isToken(name)) {
            throw new IllegalArgumentException("An OTLP/HTTP header name is not valid (an HTTP token is expected: letters,"
                    + " digits and !#$%&'*+-.^_`|~); check that each header is written name=value, comma-separated");
        }
        if (RESERVED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("The OTLP/HTTP header '" + name + "' is set by the HTTP client and cannot be configured");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean valid = c == '\t' || (c >= 0x20 && c != 0x7f && c <= 0xff);
            if (!valid) {
                throw new IllegalArgumentException("The value of the OTLP/HTTP header '" + name + "' has a control character"
                        + " or a character above U+00FF, at index " + i);
            }
        }
    }

    private static boolean isToken(String name) {
        if (name.isEmpty()) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
            if (!valid) return false;
        }
        return true;
    }

    /**
     * Bounded exponential backoff: 100ms × 2^attempt, capped at 5s.
     * Public so tests can perform sanity checks.
     */
    public static long computeBackoffMillis(int attempt) {
        return Math.min(100L << attempt, 5_000L);
    }

    public static final class Builder {
        private URI endpoint;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private Duration requestTimeout = Duration.ofSeconds(10);
        private Duration connectTimeout = Duration.ofSeconds(10);
        private int maxRetries = 3;
        private int maxConcurrentExports = InFlightExports.DEFAULT_MAX;
        private String signalLabel = "?";
        private String contentType = "application/json";
        private Clock logClock = Clock.system();

        public Builder setEndpoint(URI endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        /**
         * Adds a header sent with every request; a {@code null} name or value is ignored.
         *
         * @throws IllegalArgumentException for a name that is no token, that the HTTP client reserves (such as
         *         {@code Host}), or a value with a control character or a character above U+00FF. The message quotes
         *         no value, and a name only when it is a valid token: a header written with a colon
         *         ({@code Name: value=...}) puts its credential in the name.
         */
        public Builder addHeader(String name, String value) {
            if (name == null || value == null) return this;
            checkHeader(name, value);
            headers.put(name, value);
            return this;
        }

        public Builder addAllHeaders(Map<String, String> all) {
            if (all != null) all.forEach(this::addHeader);
            return this;
        }

        public Builder setRequestTimeout(Duration timeout) {
            if (timeout != null && !timeout.isNegative() && !timeout.isZero()) {
                this.requestTimeout = timeout;
            }
            return this;
        }

        public Builder setConnectTimeout(Duration timeout) {
            if (timeout != null && !timeout.isNegative() && !timeout.isZero()) {
                this.connectTimeout = timeout;
            }
            return this;
        }

        public Builder setMaxRetries(int n) {
            if (n >= 0) this.maxRetries = n;
            return this;
        }

        /**
         * How many exports run at once, {@value InFlightExports#DEFAULT_MAX} by default; past it a batch is dropped
         * (see {@link InFlightExports}).
         *
         * @throws IllegalArgumentException if {@code n} is less than 1
         */
        public Builder setMaxConcurrentExports(int n) {
            this.maxConcurrentExports = InFlightExports.checkMax(n);
            return this;
        }

        /** Label used for retry log messages (e.g. {@code "traces"}, {@code "metrics"}, {@code "logs"}). */
        public Builder setSignalLabel(String label) {
            if (label != null) this.signalLabel = label;
            return this;
        }

        /** {@code Content-Type} of the requests, that of the payload's encoding; {@code application/json} by default. */
        public Builder setContentType(String contentType) {
            if (contentType != null) this.contentType = contentType;
            return this;
        }

        /** What spaces the messages about failed exports, see {@link FailureLog}; for the tests. */
        Builder setLogClock(Clock clock) {
            this.logClock = clock;
            return this;
        }

        public OtlpHttpSender build() {
            if (endpoint == null) throw new IllegalStateException("no endpoint set");
            return new OtlpHttpSender(this);
        }
    }
}
