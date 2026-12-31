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
 * Humboldt OTLP gRPC Exporter — pushes spans, metrics and logs to an OpenTelemetry Collector over OTLP/gRPC
 * ({@code otel.exporter.otlp.protocol=grpc}, port 4317 by default).
 *
 * <ul>
 *   <li>one unary call per batch: {@code /opentelemetry.proto.collector.trace.v1.TraceService/Export},
 *       {@code .metrics.v1.MetricsService/Export} and {@code .logs.v1.LogsService/Export}, carrying the protobuf
 *       messages that the OTLP/HTTP exporters post, encoded by the same encoders</li>
 *   <li>transport: Chappe's gRPC client, cleartext HTTP/2 with prior knowledge for an {@code http://} endpoint, TLS
 *       with ALPN {@code h2} for an {@code https://} one; the headers go as gRPC metadata, the timeout as the
 *       deadline of each call ({@code grpc-timeout})</li>
 *   <li>retry with bounded exponential backoff of the statuses OTLP calls retryable</li>
 * </ul>
 */
module io.vidocq.microprofile.humboldt.exporter.otlp.grpc {

    requires transitive io.vidocq.microprofile.humboldt.exporter.otlp.http;
    requires io.vidocq.transport.chappe.grpc.client;

    exports io.vidocq.microprofile.humboldt.exporter.otlp.grpc;
}
