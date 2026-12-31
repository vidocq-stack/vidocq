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
/**
 * Humboldt Runtime — autoconfig.
 *
 * <p>{@link io.vidocq.microprofile.humboldt.runtime.HumboldtAutoConfigure#configure()} reads the
 * {@code OTEL_*} environment variables (and a subset of
 * {@code MP_TELEMETRY_*}) and assembles:</p>
 * <ul>
 *   <li>{@code SdkTracerProvider} + sampler + Simple/Batch processor + OTLP exporter
 *   <li>{@code SdkMeterProvider} + {@code PeriodicMetricReader} + OTLP exporter
 *   <li>{@code SdkLoggerProvider} + Simple/Batch processor + OTLP exporter
 *   <li>{@code ContextPropagators} W3C (TraceContext + Baggage)
 *   <li>{@code Resource} derived from {@code OTEL_SERVICE_NAME} + {@code OTEL_RESOURCE_ATTRIBUTES}
 * </ul>
 *
 * <p>The {@link io.vidocq.microprofile.humboldt.runtime.AutoConfiguredHumboldt} handle exposes
 * all providers and allows an orderly shutdown.</p>
 */
module io.vidocq.microprofile.humboldt.runtime {

    requires transitive io.vidocq.microprofile.humboldt.api;
    requires transitive io.vidocq.microprofile.humboldt.sdk.common;
    requires transitive io.vidocq.microprofile.humboldt.sdk.trace;
    requires transitive io.vidocq.microprofile.humboldt.sdk.metric;
    requires transitive io.vidocq.microprofile.humboldt.sdk.log;
    requires transitive io.vidocq.microprofile.humboldt.propagator.w3c;
    requires transitive io.vidocq.microprofile.humboldt.exporter.otlp.http;
    // OTLP over gRPC, when the application brings humboldt-exporter-otlp-grpc (the Vidocq Telemetry extension does):
    // without it, otel.exporter.otlp.protocol=grpc fails the start with a message that names the artifact.
    requires static io.vidocq.microprofile.humboldt.exporter.otlp.grpc;
    requires transitive io.opentelemetry.api;
    requires java.logging;
    // JvmMetricsBinder uses java.lang.management.* (MemoryMXBean, ThreadMXBean, etc.)
    // + com.sun.management.OperatingSystemMXBean (cpu).
    requires java.management;
    requires jdk.management;

    exports io.vidocq.microprofile.humboldt.runtime;
}
