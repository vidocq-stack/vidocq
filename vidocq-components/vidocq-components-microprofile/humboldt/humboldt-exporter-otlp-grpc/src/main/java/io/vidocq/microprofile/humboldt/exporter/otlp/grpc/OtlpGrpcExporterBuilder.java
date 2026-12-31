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

import io.vidocq.transport.chappe.grpc.client.GrpcRequest;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.InFlightExports;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpHttpSender;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLContext;

/**
 * Settings shared by the builders of the three OTLP/gRPC exporters (spans, metrics, logs): endpoint, headers, timeouts,
 * retry budget and TLS context. A {@code null} value, a non-positive duration or a negative retry count is ignored
 * and the previous value is kept, as the OTLP/HTTP builders do; an endpoint or a header that gRPC cannot carry is
 * refused with an {@link IllegalArgumentException}, so that a wrong configuration stops the start.
 *
 * @param <B> the concrete builder type, returned by every setter so that calls chain
 */
public abstract sealed class OtlpGrpcExporterBuilder<B extends OtlpGrpcExporterBuilder<B>>
        permits OtlpGrpcSpanExporter.Builder, OtlpGrpcMetricExporter.Builder, OtlpGrpcLogExporter.Builder {

    /** The OTLP/gRPC endpoint of a collector on this host: port 4317, cleartext HTTP/2. */
    static final String DEFAULT_ENDPOINT = "http://localhost:4317";

    private final String service;
    private final String signalLabel;
    private URI endpoint = URI.create(DEFAULT_ENDPOINT);
    private final List<Map.Entry<String, String>> headers = new ArrayList<>();
    private Duration timeout = Duration.ofSeconds(10);
    private Duration connectTimeout = Duration.ofSeconds(10);
    private int maxRetries = 3;
    private int maxConcurrentExports = InFlightExports.DEFAULT_MAX;
    private SSLContext sslContext;

    OtlpGrpcExporterBuilder(String service, String signalLabel) {
        this.service = service;
        this.signalLabel = signalLabel;
    }

    /** Returns this builder as its concrete type. */
    abstract B self();

    /**
     * Sets the collector, {@code http://host:port} (cleartext HTTP/2) or {@code https://host:port} (TLS); the path
     * of a call is the service method, so the URL names none.
     *
     * @throws IllegalArgumentException if {@code url} is not such a URL: it is not a URI, not an {@code http} or
     *                                  {@code https} URL, or names no host (these messages name no part of it); or it
     *                                  carries user information, a path, a query or a fragment, which gRPC does not
     *                                  send (the message names its scheme, host and port only). The rest may carry a
     *                                  password or a token
     */
    public B setEndpoint(String url) {
        URI uri = OtlpHttpSender.parseEndpoint(url, "OTLP/gRPC");
        String extra = extra(uri);
        if (extra != null) {
            String hint = uri.getRawUserInfo() != null ? "; credentials go in a header" : "";
            throw new IllegalArgumentException("The OTLP/gRPC endpoint " + OtlpHttpSender.origin(uri) + " carries "
                    + extra + ": it is scheme://host:port only, as a call names its method" + hint);
        }
        this.endpoint = URI.create(uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority());
        return self();
    }

    /** What {@code uri} carries beyond {@code scheme://host:port} and a final slash; {@code null} if nothing. */
    private static String extra(URI uri) {
        String path = uri.getRawPath();
        if (uri.getRawUserInfo() != null) return "user information";
        if (path != null && !path.isEmpty() && !path.equals("/")) return "a path";
        if (uri.getRawQuery() != null) return "a query";
        if (uri.getRawFragment() != null) return "a fragment";
        return null;
    }

    /**
     * Adds a header sent as gRPC metadata with every call, its name in lower case; a {@code null} name or value is
     * ignored.
     *
     * @throws IllegalArgumentException if gRPC cannot carry it: a name outside the metadata grammar or reserved (such
     *                                  as {@code te}, {@code content-type} or {@code grpc-*}), or a value outside
     *                                  printable ASCII
     */
    public B addHeader(String name, String value) {
        if (name == null || value == null) return self();
        String key = name.strip().toLowerCase(Locale.ROOT);
        String text = value.strip();
        GrpcRequest.builder(service, "Export").metadata(key, text); // checks the name and the value
        headers.add(Map.entry(key, text));
        return self();
    }

    /** Sets the deadline of each call ({@code grpc-timeout}), 10 s by default; {@code null} or non-positive is ignored. */
    public B setTimeout(Duration timeout) {
        if (positive(timeout)) this.timeout = timeout;
        return self();
    }

    /** Bounds the connection, TLS handshake included, 10 s by default; {@code null} or non-positive is ignored. */
    public B setConnectTimeout(Duration timeout) {
        if (positive(timeout)) this.connectTimeout = timeout;
        return self();
    }

    /** Sets how many times a call that ends with a retryable status is made again, 3 by default; negative is ignored. */
    public B setMaxRetries(int n) {
        if (n >= 0) this.maxRetries = n;
        return self();
    }

    /**
     * Sets how many batches are sent at once, 8 by default: each holds a virtual thread and a stream until the
     * collector answers or its retries are spent. A batch exported while that many are still sent is dropped at once,
     * and counted in a warning of its own, at a bounded rate.
     *
     * @throws IllegalArgumentException if {@code n} is less than 1
     */
    public B setMaxConcurrentExports(int n) {
        this.maxConcurrentExports = InFlightExports.checkMax(n);
        return self();
    }

    /** Sets the TLS context of an {@code https} endpoint; the JVM's default one if not set, {@code null} is ignored. */
    public B setSslContext(SSLContext sslContext) {
        if (sslContext != null) this.sslContext = sslContext;
        return self();
    }

    private static boolean positive(Duration duration) {
        return duration != null && !duration.isNegative() && !duration.isZero();
    }

    /** Builds the transport configured by this builder; it connects on its first call. */
    final OtlpGrpcSender newSender() {
        return new OtlpGrpcSender(new OtlpGrpcSender.Settings(endpoint, service, signalLabel, List.copyOf(headers),
                timeout, connectTimeout, maxRetries, sslContext, maxConcurrentExports));
    }
}
