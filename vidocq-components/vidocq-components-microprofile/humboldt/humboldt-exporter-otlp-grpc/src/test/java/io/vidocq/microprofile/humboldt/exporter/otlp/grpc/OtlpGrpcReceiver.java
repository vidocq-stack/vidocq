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

import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcRoutes;
import io.vidocq.transport.chappe.grpc.GrpcStatus;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLContext;

/**
 * An OTLP/gRPC receiver for the tests: Chappe's server with the three {@code Export} methods of the OTLP collector
 * services, over cleartext HTTP/2 or TLS. It records every call and answers the statuses it was told to, then
 * {@code OK} with an empty {@code ExportXxxServiceResponse}.
 */
final class OtlpGrpcReceiver implements AutoCloseable {

    static final String TRACES = "/opentelemetry.proto.collector.trace.v1.TraceService/Export";
    static final String METRICS = "/opentelemetry.proto.collector.metrics.v1.MetricsService/Export";
    static final String LOGS = "/opentelemetry.proto.collector.logs.v1.LogsService/Export";

    /** A call the receiver served; {@code message} is the request message in hexadecimal. */
    record Call(String path, String message, String authorization, String team, Optional<Duration> deadline,
            String contentType) {}

    private final BlockingQueue<Call> calls = new LinkedBlockingQueue<>();
    private final Deque<Integer> statuses = new ArrayDeque<>();
    private volatile String statusMessage;
    private volatile CountDownLatch gate;
    private final AtomicInteger held = new AtomicInteger();
    private final Server server;
    private final String scheme;

    private OtlpGrpcReceiver(SSLContext tls) {
        Router.Builder router = Router.builder();
        for (String path : new String[] {TRACES, METRICS, LOGS}) {
            router.add(GrpcRoutes.grpc(path, call -> serve(path, call)));
        }
        Server.Builder builder = Server.builder().port(0).handler(router.build());
        if (tls != null) builder.tls(tls);
        this.server = builder.build();
        this.scheme = tls == null ? "http" : "https";
        server.start();
    }

    /** A receiver in cleartext HTTP/2 (h2c, prior knowledge). */
    static OtlpGrpcReceiver cleartext() {
        return new OtlpGrpcReceiver(null);
    }

    /** A receiver over TLS, with ALPN {@code h2}. */
    static OtlpGrpcReceiver tls(SSLContext serverContext) {
        return new OtlpGrpcReceiver(serverContext);
    }

    private void serve(String path, GrpcCall call) throws IOException {
        byte[] message = call.receive();
        CountDownLatch holding = gate;
        if (holding != null) held.incrementAndGet(); // counted before the call is seen: take() then sees it held
        calls.add(new Call(path, HexFormat.of().formatHex(message), call.metadata().firstOrNull("authorization"),
                call.metadata().firstOrNull("x-team"), call.deadline(), call.contentType()));
        if (holding != null) awaitAnswers(holding);
        Integer status;
        synchronized (statuses) {
            status = statuses.poll();
        }
        if (status == null || status == GrpcStatus.OK) {
            call.send(new byte[0]);
            call.complete(GrpcStatus.OK, "");
        } else {
            String scripted = statusMessage;
            call.complete(status, scripted != null ? scripted : "scripted status " + status);
        }
    }

    /** A collector that takes the calls and answers none, until {@link #releaseAnswers()} (30 s at most). */
    void holdAnswers() {
        gate = new CountDownLatch(1);
    }

    /** Answers the calls held, and those to come. */
    void releaseAnswers() {
        CountDownLatch current = gate;
        if (current != null) current.countDown();
    }

    /** How many calls wait for an answer now. */
    int held() {
        return held.get();
    }

    private void awaitAnswers(CountDownLatch current) {
        try {
            if (!current.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("answers held for 30 s");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } finally {
            held.decrementAndGet();
        }
    }

    /** The message of the statuses other than {@code OK} answered from now on, instead of the scripted one. */
    void statusMessage(String message) {
        this.statusMessage = message;
    }

    /** Answers the next calls with {@code codes}, in order, then {@code OK}. */
    void answer(int... codes) {
        synchronized (statuses) {
            for (int code : codes) statuses.add(code);
        }
    }

    /** The endpoint of this receiver, {@code http://127.0.0.1:port} or {@code https://localhost:port}. */
    String endpoint() {
        String host = scheme.equals("https") ? "localhost" : "127.0.0.1";
        return scheme + "://" + host + ":" + server.port();
    }

    /** The next call served, waiting up to 10 s. */
    Call take() throws InterruptedException {
        Call call = calls.poll(10, TimeUnit.SECONDS);
        if (call == null) throw new AssertionError("no call reached the receiver");
        return call;
    }

    /** How many calls are recorded and not taken yet. */
    int pending() {
        return calls.size();
    }

    @Override
    public void close() {
        server.stop();
    }
}
