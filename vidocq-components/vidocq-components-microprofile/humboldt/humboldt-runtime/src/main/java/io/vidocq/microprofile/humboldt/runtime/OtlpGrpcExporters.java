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
package io.vidocq.microprofile.humboldt.runtime;

import io.vidocq.microprofile.humboldt.exporter.otlp.grpc.OtlpGrpcExporterBuilder;
import io.vidocq.microprofile.humboldt.exporter.otlp.grpc.OtlpGrpcLogExporter;
import io.vidocq.microprofile.humboldt.exporter.otlp.grpc.OtlpGrpcMetricExporter;
import io.vidocq.microprofile.humboldt.exporter.otlp.grpc.OtlpGrpcSpanExporter;
import io.vidocq.microprofile.humboldt.sdk.log.export.LogRecordExporter;
import io.vidocq.microprofile.humboldt.sdk.metric.export.MetricExporter;
import io.vidocq.microprofile.humboldt.sdk.trace.export.SpanExporter;

import java.util.Map;

/**
 * The OTLP/gRPC exporters of {@code humboldt-exporter-otlp-grpc}, which {@code humboldt-runtime} reads only
 * {@code requires static}: this class is the one that names their types, so that it alone fails to load
 * ({@link NoClassDefFoundError}) when the module is not there, and {@link HumboldtAutoConfigure} turns that into a
 * start failure that names the artifact.
 */
final class OtlpGrpcExporters {

    private OtlpGrpcExporters() {}

    static SpanExporter span(OtlpTarget target) {
        return configure(OtlpGrpcSpanExporter.builder(), target).build();
    }

    static MetricExporter metric(OtlpTarget target) {
        return configure(OtlpGrpcMetricExporter.builder(), target).build();
    }

    static LogRecordExporter log(OtlpTarget target) {
        return configure(OtlpGrpcLogExporter.builder(), target).build();
    }

    /**
     * Sets the endpoint, the headers and the timeout of {@code target} on {@code builder}.
     *
     * @throws IllegalArgumentException naming the key, for an endpoint or a header gRPC cannot carry
     */
    private static <B extends OtlpGrpcExporterBuilder<B>> B configure(B builder, OtlpTarget target) {
        try {
            builder.setEndpoint(target.endpoint());
        } catch (IllegalArgumentException e) {
            throw HumboldtAutoConfigure.endpointRefused(target, e);
        }
        for (Map.Entry<String, String> header : target.headers()) {
            try {
                builder.addHeader(header.getKey(), header.getValue());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(HumboldtAutoConfigure.named(HumboldtAutoConfigure.OTLP_HEADERS)
                        + ": header '" + header.getKey() + "' cannot be sent as gRPC metadata: " + e.getMessage(), e);
            }
        }
        return builder.setTimeout(target.timeout());
    }
}
