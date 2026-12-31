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
package io.vidocq.microprofile.humboldt.otel.interop;

import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.metric.data.MetricData;
import io.vidocq.microprofile.humboldt.sdk.metric.export.MetricExporter;

import java.util.ArrayList;
import java.util.Collection;

/**
 * Adapts an {@link io.opentelemetry.sdk.metrics.export.MetricExporter OTel MetricExporter}
 * into a {@link MetricExporter Humboldt MetricExporter}. This lets harnesses retrieve an
 * exporter provided through the {@code ConfigurableMetricExporterProvider} SPI (such as
 * the MicroProfile Telemetry TCK {@code InMemoryMetricExporter}) without re-implementing
 * collection on the Humboldt side.
 *
 * <p>Symmetric to {@link OtelSpanExporterBridge}. Humboldt {@code MetricData} → OTel
 * {@code MetricData} mapping is performed via {@link MetricDataMapper}.</p>
 */
public final class OtelMetricExporterBridge implements MetricExporter {

    private final io.opentelemetry.sdk.metrics.export.MetricExporter delegate;

    public OtelMetricExporterBridge(io.opentelemetry.sdk.metrics.export.MetricExporter delegate) {
        this.delegate = delegate;
    }

    @Override
    public CompletableResultCode export(Collection<MetricData> metrics) {
        var otelMetrics = new ArrayList<io.opentelemetry.sdk.metrics.data.MetricData>(metrics.size());
        for (MetricData m : metrics) {
            try {
                otelMetrics.add(MetricDataMapper.toOtel(m));
            } catch (RuntimeException _) {
                // Skip metrics that cannot be mapped (types unsupported by the mapper)
            }
        }
        var otelResult = delegate.export(otelMetrics);
        return adapt(otelResult);
    }

    @Override
    public CompletableResultCode flush() {
        return adapt(delegate.flush());
    }

    @Override
    public CompletableResultCode shutdown() {
        return adapt(delegate.shutdown());
    }

    private static CompletableResultCode adapt(io.opentelemetry.sdk.common.CompletableResultCode otelResult) {
        // If the OTel result is already completed (synchronous case — in-memory exporters
        // marshal immediately), take the shortcut without an async Humboldt wrapper.
        if (otelResult.isDone()) {
            return otelResult.isSuccess() ? CompletableResultCode.ofSuccess() : CompletableResultCode.ofFailure();
        }
        // Otherwise, attach an OTel whenComplete that would propagate the result to a
        // Humboldt result initially created as "pending".
        // The humboldt.CompletableResultCode API does not expose a public constructor for
        // a pending result — so return aggregated success/failure via join.
        otelResult.join(10, java.util.concurrent.TimeUnit.SECONDS);
        return otelResult.isSuccess() ? CompletableResultCode.ofSuccess() : CompletableResultCode.ofFailure();
    }
}
