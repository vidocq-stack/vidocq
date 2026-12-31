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
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpJsonEncoder;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpProtoSpanEncoder;
import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;
import io.vidocq.microprofile.humboldt.sdk.trace.data.SpanData;
import io.vidocq.microprofile.humboldt.sdk.trace.export.SpanExporter;

import java.util.Collection;

/**
 * OTLP/HTTP exporter (http/json or http/protobuf) for spans — delegates transport to
 * {@link OtlpHttpSender} (shared with metrics and logs).
 *
 * <p>Default endpoint: {@code http://localhost:4318/v1/traces}.</p>
 */
public final class OtlpHttpSpanExporter extends OtlpHttpExporter implements SpanExporter {

    private OtlpHttpSpanExporter(OtlpHttpSender sender, OtlpProtocol protocol) {
        super(sender, protocol);
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        if (stopped()) return CompletableResultCode.ofFailure();
        if (spans.isEmpty()) return CompletableResultCode.ofSuccess();
        return send(() -> OtlpProtoSpanEncoder.encode(spans), () -> OtlpJsonEncoder.encode(spans));
    }

    /**
     * Bounded exponential backoff — delegated to {@link OtlpHttpSender#computeBackoffMillis(int)}.
     * Kept public for backwards compatibility (used by E2E tests).
     */
    public static long computeBackoffMillis(int attempt) {
        return OtlpHttpSender.computeBackoffMillis(attempt);
    }

    /** Builder of {@link OtlpHttpSpanExporter}; default endpoint {@code http://localhost:4318/v1/traces}. */
    public static final class Builder extends OtlpHttpExporterBuilder<Builder> {
        private Builder() {
            super("http://localhost:4318/v1/traces", "traces");
        }

        @Override
        Builder self() {
            return this;
        }

        public OtlpHttpSpanExporter build() {
            return new OtlpHttpSpanExporter(newSender(), protocol());
        }
    }
}
