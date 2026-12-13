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

import io.vidocq.humboldt.sdk.common.Clock;
import io.vidocq.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.humboldt.sdk.common.ExportContext;
import io.vidocq.humboldt.sdk.common.FailureLog;
import io.vidocq.humboldt.sdk.common.Releasable;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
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
 * at the end (success / definitive failure after {@code maxRetries}).</p>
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
    /** The results of the requests sent and not answered yet. */
    private final Set<CompletableResultCode> inFlight = ConcurrentHashMap.newKeySet();
    private final FailureLog failures;

    private OtlpHttpSender(Builder b) {
        this.endpoint = b.endpoint;
        this.headers = Map.copyOf(b.headers);
        this.requestTimeout = b.requestTimeout;
        this.connectTimeout = b.connectTimeout;
        this.maxRetries = b.maxRetries;
        this.signalLabel = b.signalLabel;
        this.contentType = b.contentType;
        this.failures = new FailureLog(LOG, b.logClock);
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
        HttpRequest.Builder reqB = HttpRequest.newBuilder(endpoint)
                .timeout(requestTimeout)
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(reqB::header);
        HttpRequest req = reqB.build();

        CompletableResultCode result = new CompletableResultCode();
        inFlight.add(result);
        result.whenComplete(() -> inFlight.remove(result));
        Thread.ofVirtual().start(ExportContext.wrap(() -> sendWithRetry(req, result, 0)));
        return result;
    }

    /**
     * Completes once every request sent so far is answered (or has failed for good): the exporters' {@code flush} and
     * {@code shutdown} return it, so that their success means the data reached the collector (BUG-20261029-04).
     */
    public CompletableResultCode flush() {
        return CompletableResultCode.ofAll(List.copyOf(inFlight));
    }

    private void sendWithRetry(HttpRequest req, CompletableResultCode result, int attempt) {
        HttpClient current = client.get();
        if (current == null) {
            LOG.log(Level.WARNING, "OTLP {0} exporter released for a checkpoint: the batch is dropped", signalLabel);
            result.fail();
            return;
        }
        try {
            HttpResponse<String> resp = current.send(req, HttpResponse.BodyHandlers.ofString());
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
            if (attempt < maxRetries) {
                long backoffMs = computeBackoffMillis(attempt);
                LOG.log(Level.DEBUG,
                        "OTLP {0} send failed (attempt {1}/{2}): {3} — retrying in {4}ms",
                        signalLabel, attempt + 1, maxRetries, e.toString(), backoffMs);
                try {
                    Thread.sleep(backoffMs);
                    sendWithRetry(req, result, attempt + 1);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    result.fail();
                }
                return;
            }
            LOG.log(Level.DEBUG, "OTLP " + signalLabel + " send permanently failed", e);
            failures.failed(() -> exportTo(signalLabel, endpoint) + " failed, its data is dropped: " + e);
            result.fail();
        }
    }

    /**
     * How a message names an export: {@code OTLP traces export to http://localhost:4318/v1/traces}, without the user
     * information and the query an endpoint may carry.
     */
    public static String exportTo(String signalLabel, URI endpoint) {
        String port = endpoint.getPort() < 0 ? "" : ":" + endpoint.getPort();
        return "OTLP " + signalLabel + " export to " + endpoint.getScheme() + "://" + endpoint.getHost() + port
                + endpoint.getRawPath();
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
        StringBuilder out = new StringBuilder(kept + 32);
        for (int i = 0; i < kept; i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\r' -> out.append("\\r");
                case '\n' -> out.append("\\n");
                case '\t' -> out.append("\\t");
                default -> {
                    if (Character.isISOControl(c) || c == 0x2028 || c == 0x2029) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        if (text.length() > kept) out.append("... (").append(text.length() - kept).append(" more characters)");
        return out.toString();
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
        private String signalLabel = "?";
        private String contentType = "application/json";
        private Clock logClock = Clock.system();

        public Builder setEndpoint(URI endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        public Builder addHeader(String name, String value) {
            if (name != null && value != null) headers.put(name, value);
            return this;
        }

        public Builder addAllHeaders(Map<String, String> all) {
            if (all != null) headers.putAll(all);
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
