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

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.vidocq.microprofile.humboldt.sdk.common.InstrumentationScope;
import io.vidocq.microprofile.humboldt.sdk.common.Resource;
import io.vidocq.microprofile.humboldt.sdk.log.data.LogRecordData;
import io.vidocq.microprofile.humboldt.sdk.metric.data.AggregationTemporality;
import io.vidocq.microprofile.humboldt.sdk.metric.data.InstrumentType;
import io.vidocq.microprofile.humboldt.sdk.metric.data.LongPointData;
import io.vidocq.microprofile.humboldt.sdk.metric.data.MetricData;
import io.vidocq.microprofile.humboldt.sdk.trace.data.SpanData;
import io.vidocq.microprofile.humboldt.sdk.trace.data.StatusData;

import java.util.List;

/** One span, one metric and one log record, the batches the tests export. */
final class TestData {

    private static final SpanContext CTX = SpanContext.create(
            "0123456789abcdef0123456789abcdef", "0123456789abcdef",
            TraceFlags.getSampled(), TraceState.getDefault());
    private static final Resource SERVICE = Resource.create(Attributes.of(
            AttributeKey.stringKey("service.name"), "humboldt-grpc"));
    private static final InstrumentationScope SCOPE = InstrumentationScope.of("io.vidocq.test");

    private TestData() {}

    static List<SpanData> spans() {
        return List.of(new SpanData(CTX, null, "GET /grpc", SpanKind.SERVER, 1L, 2L, Attributes.empty(), List.of(),
                List.of(), StatusData.ok(), SERVICE, SCOPE));
    }

    static List<MetricData> metrics() {
        return List.of(new MetricData(SERVICE, SCOPE, "hits", "", "", InstrumentType.COUNTER,
                AggregationTemporality.CUMULATIVE, true,
                List.of(new LongPointData(1L, 2L, Attributes.empty(), 3L))));
    }

    /** A histogram whose point is a long: the encoders refuse it. */
    static List<MetricData> unencodableMetrics() {
        return unencodableMetrics("m");
    }

    /** A histogram named {@code name} whose point is a long: the encoders refuse it. */
    static List<MetricData> unencodableMetrics(String name) {
        return List.of(new MetricData(SERVICE, SCOPE, name, "", "", InstrumentType.HISTOGRAM,
                AggregationTemporality.CUMULATIVE, false,
                List.of(new LongPointData(1L, 2L, Attributes.empty(), 7L))));
    }

    static List<LogRecordData> logs() {
        return List.of(new LogRecordData(SERVICE, SCOPE, 1L, 2L, CTX, Severity.INFO, "INFO", "hello",
                Attributes.empty(), ""));
    }
}
