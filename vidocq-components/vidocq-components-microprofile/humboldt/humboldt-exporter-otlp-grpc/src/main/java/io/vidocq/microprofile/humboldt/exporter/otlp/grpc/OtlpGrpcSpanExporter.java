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

import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpProtoSpanEncoder;
import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.trace.data.SpanData;
import io.vidocq.microprofile.humboldt.sdk.trace.export.SpanExporter;

import java.util.Collection;

/**
 * OTLP/gRPC exporter for spans: one {@code opentelemetry.proto.collector.trace.v1.TraceService/Export} call per batch.
 *
 * <p>Default endpoint: {@code http://localhost:4317}.</p>
 */
public final class OtlpGrpcSpanExporter extends OtlpGrpcExporter implements SpanExporter {

    private OtlpGrpcSpanExporter(OtlpGrpcSender sender) {
        super(sender);
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        return export(spans, () -> OtlpProtoSpanEncoder.encode(spans));
    }

    /** Builder of {@link OtlpGrpcSpanExporter}; default endpoint {@code http://localhost:4317}. */
    public static final class Builder extends OtlpGrpcExporterBuilder<Builder> {
        private Builder() {
            super("opentelemetry.proto.collector.trace.v1.TraceService", "traces");
        }

        @Override
        Builder self() {
            return this;
        }

        public OtlpGrpcSpanExporter build() {
            return new OtlpGrpcSpanExporter(newSender());
        }
    }
}
