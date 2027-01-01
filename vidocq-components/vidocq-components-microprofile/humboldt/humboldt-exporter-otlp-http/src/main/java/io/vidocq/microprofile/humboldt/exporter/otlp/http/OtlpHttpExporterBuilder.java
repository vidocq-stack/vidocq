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
package io.vidocq.microprofile.humboldt.exporter.otlp.http;

import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpHttpSender;

import java.net.URI;
import java.time.Duration;

/**
 * Settings shared by the builders of the three OTLP/HTTP exporters (spans, metrics, logs): endpoint, protocol,
 * headers, timeouts and retry budget. Invalid values (a {@code null} header, a non-positive timeout, a negative retry count)
 * are ignored and the previous value is kept. The protocol is {@link OtlpProtocol#HTTP_PROTOBUF}, the
 * OpenTelemetry default, unless set.
 *
 * <p>Each signal's builder fixes its default endpoint and signal label and builds its exporter from
 * {@link #newSender()}.</p>
 *
 * @param <B> the concrete builder type, returned by every setter so that calls chain
 */
public abstract sealed class OtlpHttpExporterBuilder<B extends OtlpHttpExporterBuilder<B>>
        permits OtlpHttpSpanExporter.Builder, OtlpHttpMetricExporter.Builder, OtlpHttpLogExporter.Builder {

    private final OtlpHttpSender.Builder sender = OtlpHttpSender.builder();
    private OtlpProtocol protocol = OtlpProtocol.HTTP_PROTOBUF;

    OtlpHttpExporterBuilder(String defaultEndpoint, String signalLabel) {
        sender.setEndpoint(URI.create(defaultEndpoint)).setSignalLabel(signalLabel);
    }

    /** Returns this builder as its concrete type. */
    abstract B self();

    /**
     * Sets the collector URL the exporter posts to.
     *
     * @throws IllegalArgumentException if {@code url} is not an {@code http} or {@code https} URL that names a host;
     *                                  the message does not quote it, as it may carry a password
     */
    public B setEndpoint(String url) {
        sender.setEndpoint(OtlpHttpSender.parseEndpoint(url, "OTLP/HTTP"));
        return self();
    }

    /**
     * Sets the encoding of the requests: {@link OtlpProtocol#HTTP_PROTOBUF}, the default, or
     * {@link OtlpProtocol#HTTP_JSON}; {@code null} is ignored.
     *
     * @throws IllegalArgumentException for {@link OtlpProtocol#GRPC}: OTLP over gRPC is exported by the exporters of
     *                                  {@code humboldt-exporter-otlp-grpc}, not over OTLP/HTTP
     */
    public B setProtocol(OtlpProtocol protocol) {
        if (protocol == OtlpProtocol.GRPC) {
            throw new IllegalArgumentException("An OTLP/HTTP exporter speaks http/protobuf or http/json, not grpc:"
                    + " OTLP over gRPC is exported by the exporters of io.vidocq.microprofile.humboldt:humboldt-exporter-otlp-grpc");
        }
        if (protocol != null) this.protocol = protocol;
        return self();
    }

    /**
     * Adds a header sent with every request; a {@code null} name or value is ignored.
     *
     * @throws IllegalArgumentException if the name is no HTTP token or is one the HTTP client sets itself
     *                                  ({@code Host}, {@code Content-Length}, ...), or the value has a control
     *                                  character or a character above U+00FF; the message quotes no value
     */
    public B addHeader(String name, String value) {
        sender.addHeader(name, value);
        return self();
    }

    /** Sets the per-request timeout; a {@code null}, zero or negative duration is ignored. */
    public B setRequestTimeout(Duration timeout) {
        sender.setRequestTimeout(timeout);
        return self();
    }

    /** Sets the connection timeout; a {@code null}, zero or negative duration is ignored. */
    public B setConnectTimeout(Duration timeout) {
        sender.setConnectTimeout(timeout);
        return self();
    }

    /** Sets how many times a retryable failure is retried; a negative count is ignored. */
    public B setMaxRetries(int n) {
        sender.setMaxRetries(n);
        return self();
    }

    /**
     * Sets how many batches are sent at once, 8 by default: each holds a virtual thread and a connection until the
     * collector answers or its retries are spent. A batch exported while that many are still sent is dropped at once,
     * and counted in a warning of its own, at a bounded rate.
     *
     * @throws IllegalArgumentException if {@code n} is less than 1
     */
    public B setMaxConcurrentExports(int n) {
        sender.setMaxConcurrentExports(n);
        return self();
    }

    /** The protocol of the exporter this builder builds. */
    final OtlpProtocol protocol() {
        return protocol;
    }

    /** Builds the transport configured by this builder. */
    final OtlpHttpSender newSender() {
        return sender.setContentType(protocol.contentType()).build();
    }
}
