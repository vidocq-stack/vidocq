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
 * Humboldt OTLP HTTP Exporter — pushes spans, metrics and logs to an OpenTelemetry Collector over OTLP/HTTP.
 *
 * <ul>
 *   <li>two encodings, chosen per exporter with {@link io.vidocq.microprofile.humboldt.exporter.otlp.http.OtlpProtocol}:
 *       {@code http/protobuf} (the protobuf binary format of the opentelemetry-proto messages,
 *       {@code application/x-protobuf}, the default) and {@code http/json} (OTLP/JSON, {@code application/json});
 *       both encoders are hand-written, with no dependency beyond the Humboldt SDK</li>
 *   <li>transport via the JDK {@link java.net.http.HttpClient}, on virtual threads</li>
 *   <li>simple retry on 5xx (bounded exponential backoff)</li>
 * </ul>
 *
 * <p>OTLP over gRPC ({@code grpc}) is exported by {@code humboldt-exporter-otlp-grpc}, on Chappe's gRPC client; it
 * reuses the protobuf encoders of this module, exported to it alone.</p>
 */
// The module of the qualified export below is built after this one: its absence here is expected.
@SuppressWarnings("module")
module io.vidocq.microprofile.humboldt.exporter.otlp.http {

    requires transitive io.vidocq.microprofile.humboldt.sdk.trace;
    requires transitive io.vidocq.microprofile.humboldt.sdk.metric;
    requires transitive io.vidocq.microprofile.humboldt.sdk.log;
    requires java.net.http;
    requires java.logging;

    // For E2E tests that use com.sun.net.httpserver (JDK in-process HttpServer).
    // 'static' = compile-time only; the module remains outside the runtime graph.
    requires static jdk.httpserver;

    exports io.vidocq.microprofile.humboldt.exporter.otlp.http;
    // The protobuf encoders, for the OTLP/gRPC exporters: the same ExportXxxServiceRequest messages.
    exports io.vidocq.microprofile.humboldt.exporter.otlp.http.internal to io.vidocq.microprofile.humboldt.exporter.otlp.grpc;
}
