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

import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpHttpSender;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpProtoMetricEncoder;
import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.metric.data.MetricData;
import io.vidocq.microprofile.humboldt.sdk.metric.export.MetricExporter;

import java.util.Collection;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OTLP/gRPC exporter for metrics: one {@code opentelemetry.proto.collector.metrics.v1.MetricsService/Export} call per
 * batch.
 *
 * <p>Default endpoint: {@code http://localhost:4317}.</p>
 */
public final class OtlpGrpcMetricExporter extends OtlpGrpcExporter implements MetricExporter {

    private static final System.Logger LOG = System.getLogger(OtlpGrpcMetricExporter.class.getName());

    private final AtomicBoolean unencodableBatchLogged = new AtomicBoolean(false);

    private OtlpGrpcMetricExporter(OtlpGrpcSender sender) {
        super(sender);
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Encodes and sends {@code metrics}. A batch that {@link OtlpProtoMetricEncoder} rejects (a metric whose data
     * points do not match its kind) is not sent: the export fails, and the first such batch of this exporter is
     * logged at {@code WARNING}.
     */
    @Override
    public CompletableResultCode export(Collection<MetricData> metrics) {
        try {
            return export(metrics, () -> OtlpProtoMetricEncoder.encode(metrics));
        } catch (IllegalArgumentException e) {
            if (unencodableBatchLogged.compareAndSet(false, true)) {
                LOG.log(System.Logger.Level.WARNING,
                        "OTLP metric batch not exported over gRPC, it cannot be encoded: {0} (logged once per"
                                + " exporter)",
                        OtlpHttpSender.loggable(e.getMessage()));
            }
            return CompletableResultCode.ofFailure();
        }
    }

    /** Builder of {@link OtlpGrpcMetricExporter}; default endpoint {@code http://localhost:4317}. */
    public static final class Builder extends OtlpGrpcExporterBuilder<Builder> {
        private Builder() {
            super("opentelemetry.proto.collector.metrics.v1.MetricsService", "metrics");
        }

        @Override
        Builder self() {
            return this;
        }

        public OtlpGrpcMetricExporter build() {
            return new OtlpGrpcMetricExporter(newSender());
        }
    }
}
