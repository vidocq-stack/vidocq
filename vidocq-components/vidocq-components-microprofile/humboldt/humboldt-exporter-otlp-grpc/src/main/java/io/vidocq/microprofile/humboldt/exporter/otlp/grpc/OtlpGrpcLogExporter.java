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

import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpProtoLogEncoder;
import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.log.data.LogRecordData;
import io.vidocq.microprofile.humboldt.sdk.log.export.LogRecordExporter;

import java.util.Collection;

/**
 * OTLP/gRPC exporter for log records: one {@code opentelemetry.proto.collector.logs.v1.LogsService/Export} call per
 * batch.
 *
 * <p>Default endpoint: {@code http://localhost:4317}.</p>
 */
public final class OtlpGrpcLogExporter extends OtlpGrpcExporter implements LogRecordExporter {

    private OtlpGrpcLogExporter(OtlpGrpcSender sender) {
        super(sender);
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public CompletableResultCode export(Collection<LogRecordData> records) {
        return export(records, () -> OtlpProtoLogEncoder.encode(records));
    }

    /** Builder of {@link OtlpGrpcLogExporter}; default endpoint {@code http://localhost:4317}. */
    public static final class Builder extends OtlpGrpcExporterBuilder<Builder> {
        private Builder() {
            super("opentelemetry.proto.collector.logs.v1.LogsService", "logs");
        }

        @Override
        Builder self() {
            return this;
        }

        public OtlpGrpcLogExporter build() {
            return new OtlpGrpcLogExporter(newSender());
        }
    }
}
