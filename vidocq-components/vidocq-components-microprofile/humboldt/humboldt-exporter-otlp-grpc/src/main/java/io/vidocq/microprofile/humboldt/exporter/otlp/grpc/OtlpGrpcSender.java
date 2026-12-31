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
package io.vidocq.microprofile.humboldt.exporter.otlp.grpc;

import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.grpc.client.GrpcClient;
import io.vidocq.transport.chappe.grpc.client.GrpcRequest;
import io.vidocq.transport.chappe.grpc.client.GrpcResponse;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.InFlightExports;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpHttpSender;
import io.vidocq.microprofile.humboldt.sdk.common.Clock;
import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.common.ExportContext;
import io.vidocq.microprofile.humboldt.sdk.common.FailureLog;
import io.vidocq.microprofile.humboldt.sdk.common.Releasable;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;

/**
 * The transport of one OTLP/gRPC exporter: a {@link GrpcClient} on the collector, and one unary {@code Export} call
 * per batch, on a virtual thread of its own. At most {@code maxConcurrentExports} calls run at once: past that, while
 * the collector does not answer, a batch is dropped at once and counted ({@link InFlightExports}).
 *
 * <p>A call that ends with a status the OTLP specification calls retryable ({@code CANCELLED},
 * {@code DEADLINE_EXCEEDED}, {@code ABORTED}, {@code OUT_OF_RANGE}, {@code UNAVAILABLE}, {@code DATA_LOSS}) is made
 * again after the backoff of the OTLP/HTTP sender, up to the retry budget. {@code RESOURCE_EXHAUSTED} is retryable
 * only when the server sends a {@code RetryInfo}, which this sender does not read: it is final, as every other
 * status.</p>
 *
 * <p>A call runs under {@link ExportContext}: what it logs is not exported. Each attempt is logged at {@code DEBUG}; a
 * batch lost for good is a warning, at a bounded rate ({@link FailureLog}).</p>
 *
 * <p>{@link Releasable}: the client holds a connection, which a CRaC checkpoint refuses; {@link #release()} closes it
 * once what was sent is answered, {@link #reopen()} starts another client.</p>
 */
final class OtlpGrpcSender implements Releasable {

    private static final Logger LOG = System.getLogger(OtlpGrpcSender.class.getName());

    /** What the builder configured; {@code maxConcurrentExports} bounds the calls made at once. */
    record Settings(URI endpoint, String service, String signalLabel, List<Map.Entry<String, String>> headers,
            Duration timeout, Duration connectTimeout, int maxRetries, SSLContext sslContext,
            int maxConcurrentExports) {}

    private final Settings settings;
    /** Empty while released: an export then fails at once. */
    private final AtomicReference<GrpcClient> client = new AtomicReference<>();
    private final Logger logger;
    private final FailureLog failures;
    /** The calls made and not answered yet, bounded. */
    private final InFlightExports inFlight;

    OtlpGrpcSender(Settings settings) {
        this(settings, new FailureLog(LOG), Clock.system());
    }

    /**
     * @param failures what logs the batches lost for good
     * @param logClock what measures the minute between two warnings of a dropped batch
     */
    OtlpGrpcSender(Settings settings, FailureLog failures, Clock logClock) {
        this(settings, LOG, failures, logClock);
    }

    /**
     * @param logger   what logs each attempt, and the batches dropped past the bound
     * @param failures what logs the batches lost for good
     * @param logClock what measures the minute between two warnings of a dropped batch
     */
    OtlpGrpcSender(Settings settings, Logger logger, FailureLog failures, Clock logClock) {
        this.settings = settings;
        this.logger = logger;
        this.failures = failures;
        this.inFlight = new InFlightExports(settings.maxConcurrentExports(), new FailureLog(logger, logClock));
        this.client.set(newClient());
    }

    private GrpcClient newClient() {
        GrpcClient.Builder builder = GrpcClient.builder(settings.endpoint())
                .connectTimeout(settings.connectTimeout())
                .deadline(settings.timeout());
        if (settings.sslContext() != null) builder.sslContext(settings.sslContext());
        return builder.build();
    }

    URI endpoint() {
        return settings.endpoint();
    }

    /**
     * Calls {@code Export} with {@code message}, an encoded {@code ExportXxxServiceRequest}.
     *
     * @return an asynchronous result: success once the collector answers {@code OK}, possibly after retries
     */
    CompletableResultCode send(byte[] message) {
        GrpcRequest.Builder request = GrpcRequest.builder(settings.service(), "Export")
                .message(message)
                .deadline(settings.timeout());
        settings.headers().forEach(header -> request.metadata(header.getKey(), header.getValue()));
        GrpcRequest call = request.build();

        return inFlight.start(this::export, result -> callWithRetry(call, result));
    }

    /** How many batches were dropped because {@code maxConcurrentExports} calls were still running. */
    long droppedBatches() {
        return inFlight.dropped();
    }

    private void callWithRetry(GrpcRequest call, CompletableResultCode result) {
        try {
            for (int attempt = 0; ; attempt++) {
                GrpcResponse response = call(call);
                if (response == null) {
                    logger.log(Level.WARNING, "OTLP {0} exporter released for a checkpoint: the batch is dropped",
                            settings.signalLabel());
                    result.fail();
                    return;
                }
                if (response.isOk()) {
                    failures.recovered(() -> export() + " works again");
                    result.succeed();
                    return;
                }
                if (!retryable(response.status()) || attempt >= settings.maxRetries()) {
                    failures.failed(() -> export() + " failed, its data is dropped: gRPC status " + response.status()
                            + " " + OtlpHttpSender.loggable(response.statusMessage()));
                    result.fail();
                    return;
                }
                long backoffMillis = OtlpHttpSender.computeBackoffMillis(attempt);
                logger.log(Level.DEBUG, "OTLP {0} gRPC status {1} (attempt {2}/{3}): {4} - retry in {5}ms",
                        settings.signalLabel(), response.status(), attempt + 1, settings.maxRetries(),
                        OtlpHttpSender.loggable(response.statusMessage()), backoffMillis);
                Thread.sleep(backoffMillis);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            result.fail();
        }
    }

    private String export() {
        return OtlpHttpSender.exportTo(settings.signalLabel(), settings.endpoint());
    }

    /** One call on the current client; {@code null} when the exporter is released, before or during the call. */
    private GrpcResponse call(GrpcRequest call) throws InterruptedException {
        GrpcClient current = client.get();
        if (current == null) return null;
        try {
            return current.unary(call);
        } catch (IllegalStateException _) {
            return null; // closed by release() in the meantime
        }
    }

    /** The statuses the OTLP specification lists as retryable, {@code RESOURCE_EXHAUSTED} apart (see the class). */
    static boolean retryable(int status) {
        return switch (status) {
            case GrpcStatus.CANCELLED, GrpcStatus.DEADLINE_EXCEEDED, GrpcStatus.ABORTED, GrpcStatus.OUT_OF_RANGE,
                    GrpcStatus.UNAVAILABLE, GrpcStatus.DATA_LOSS -> true;
            default -> false;
        };
    }

    /** Completes once every call made so far is answered, or has failed for good. */
    CompletableResultCode flush() {
        return inFlight.flush();
    }

    /** Completes like {@link #flush()}, then closes the connection. */
    CompletableResultCode shutdown() {
        CompletableResultCode flushed = flush();
        flushed.whenComplete(() -> {
            GrpcClient current = client.getAndSet(null);
            if (current != null) current.close();
        });
        return flushed;
    }

    /**
     * Waits for the calls in flight (each within its deadline and retries), then closes the client and its
     * connection. A call still running after that wait is cut.
     */
    @Override
    public synchronized void release() {
        GrpcClient current = client.get();
        if (current == null) return;
        long waitMillis = settings.timeout().toMillis() * (settings.maxRetries() + 1L) + 5_000L;
        flush().join(waitMillis, TimeUnit.MILLISECONDS);
        client.set(null);
        current.close();
    }

    @Override
    public synchronized void reopen() {
        if (client.get() == null) client.set(newClient());
    }
}
