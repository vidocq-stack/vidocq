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

import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.grpc.GrpcRoutes;
import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.OtlpProtocol;
import io.vidocq.microprofile.humboldt.sdk.log.bridge.HumboldtJulHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code otel.exporter.otlp.protocol=grpc} in {@link HumboldtAutoConfigure}: the OTLP/gRPC exporters, their
 * endpoints, headers and timeouts, against an in-process gRPC receiver (Chappe's server, cleartext HTTP/2).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class HumboldtAutoConfigureGrpcTest {

    private static final String TRACES = "/opentelemetry.proto.collector.trace.v1.TraceService/Export";
    private static final String METRICS = "/opentelemetry.proto.collector.metrics.v1.MetricsService/Export";
    private static final String LOGS = "/opentelemetry.proto.collector.logs.v1.LogsService/Export";
    private static final String OTLP = "otlp";
    private static final String NONE = "none";

    /** "path x-team=value deadline-ms" of every call the receiver served. */
    private final List<String> calls = new CopyOnWriteArrayList<>();
    /** Path → the deadlines, in milliseconds, of the calls to it. */
    private final Map<String, List<Long>> deadlines = new java.util.concurrent.ConcurrentHashMap<>();
    private Server receiver;
    private String endpoint;

    @BeforeEach
    void startReceiver() {
        Router.Builder router = Router.builder();
        for (String path : List.of(TRACES, METRICS, LOGS)) {
            router.add(GrpcRoutes.grpc(path, call -> {
                call.receive();
                calls.add(path + " x-team=" + call.metadata().firstOrNull("x-team"));
                call.deadline().ifPresent(d -> deadlines
                        .computeIfAbsent(path, p -> new CopyOnWriteArrayList<>()).add(d.toMillis()));
                call.send(new byte[0]);
                call.complete(GrpcStatus.OK, "");
            }));
        }
        receiver = Server.builder().port(0).handler(router.build()).build();
        receiver.start();
        endpoint = "http://127.0.0.1:" + receiver.port();
    }

    @AfterEach
    void stopReceiverAndJulBridge() {
        receiver.stop();
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        for (java.util.logging.Handler h : root.getHandlers()) {
            if (h instanceof HumboldtJulHandler) root.removeHandler(h);
        }
    }

    private static Map<String, String> enabled(String traces, String metrics, String logs) {
        Map<String, String> env = new HashMap<>();
        env.put("OTEL_SDK_DISABLED", "false");
        env.put("OTEL_TRACES_EXPORTER", traces);
        env.put("OTEL_METRICS_EXPORTER", metrics);
        env.put("OTEL_LOGS_EXPORTER", logs);
        env.put("OTEL_METRIC_EXPORT_INTERVAL", "3600000");
        return env;
    }

    private static void exportOneOfEach(Map<String, String> env) {
        try (AutoConfiguredHumboldt h = HumboldtAutoConfigure.configure(EnvConfig.of(env, Map.of()))) {
            h.getTracerProvider().get("grpc").spanBuilder("exported").startSpan().end();
            h.getMeterProvider().get("grpc").counterBuilder("hits").build().add(1);
            h.getLogsBridge().get("grpc").logRecordBuilder().setBody("hello").emit();
            assertTrue(h.flush().join(20, TimeUnit.SECONDS).isSuccess(), "the flush reached the receiver");
        }
    }

    @Test
    void grpc_exports_every_signal_to_its_export_method_with_the_headers() {
        Map<String, String> env = enabled(OTLP, OTLP, OTLP);
        env.put("OTEL_EXPORTER_OTLP_PROTOCOL", "grpc");
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", endpoint);
        env.put("OTEL_EXPORTER_OTLP_HEADERS", "X-Team=core,malformed,=empty");

        exportOneOfEach(env);

        assertTrue(calls.contains(TRACES + " x-team=core"), calls::toString);
        assertTrue(calls.contains(METRICS + " x-team=core"), calls::toString);
        assertTrue(calls.contains(LOGS + " x-team=core"), calls::toString);
    }

    @Test
    void a_per_signal_grpc_protocol_and_endpoint_are_used_as_they_are() {
        Map<String, String> env = enabled(OTLP, NONE, NONE);
        env.put("OTEL_EXPORTER_OTLP_TRACES_PROTOCOL", "grpc");
        env.put("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", endpoint + "/");
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:1");

        try (AutoConfiguredHumboldt h = HumboldtAutoConfigure.configure(EnvConfig.of(env, Map.of()))) {
            h.getTracerProvider().get("grpc").spanBuilder("exported").startSpan().end();
            assertTrue(h.flush().join(20, TimeUnit.SECONDS).isSuccess());
        }

        assertEquals(List.of(TRACES + " x-team=null"), calls);
    }

    @Test
    void the_otlp_timeout_is_the_deadline_of_each_call() {
        Map<String, String> env = enabled(OTLP, NONE, OTLP);
        env.put("OTEL_EXPORTER_OTLP_PROTOCOL", "grpc");
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", endpoint);
        env.put("OTEL_EXPORTER_OTLP_TIMEOUT", "4000");
        env.put("OTEL_EXPORTER_OTLP_LOGS_TIMEOUT", "2000");

        try (AutoConfiguredHumboldt h = HumboldtAutoConfigure.configure(EnvConfig.of(env, Map.of()))) {
            h.getTracerProvider().get("grpc").spanBuilder("exported").startSpan().end();
            assertTrue(h.flush().join(20, TimeUnit.SECONDS).isSuccess());
            h.getLogsBridge().get("grpc").logRecordBuilder().setBody("hello").emit();
            assertTrue(h.flush().join(20, TimeUnit.SECONDS).isSuccess());
        }

        // The logs exporter also gets the records of the JUL bridge: every one of its calls has the logs timeout.
        assertTrue(deadlines.get(TRACES).stream().allMatch(d -> d > 2000 && d <= 4000), deadlines::toString);
        assertTrue(deadlines.get(LOGS).stream().allMatch(d -> d > 0 && d <= 2000), deadlines::toString);
    }

    @Test
    void the_default_grpc_endpoint_is_port_4317_and_is_not_given_a_signal_path() {
        EnvConfig none = EnvConfig.of(Map.of(), Map.of());
        EnvConfig base = EnvConfig.of(Map.of("OTEL_EXPORTER_OTLP_ENDPOINT", "http://collector:4317"), Map.of());

        assertEquals("http://localhost:4317", HumboldtAutoConfigure.otlpEndpoint(
                none, OtlpProtocol.GRPC, "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "/v1/traces"));
        assertEquals("http://collector:4317", HumboldtAutoConfigure.otlpEndpoint(
                base, OtlpProtocol.GRPC, "OTEL_EXPORTER_OTLP_METRICS_ENDPOINT", "/v1/metrics"));
        assertEquals("http://localhost:4318/v1/logs", HumboldtAutoConfigure.otlpEndpoint(
                none, OtlpProtocol.HTTP_PROTOBUF, "OTEL_EXPORTER_OTLP_LOGS_ENDPOINT", "/v1/logs"));
    }

    @Test
    void a_grpc_endpoint_with_a_path_fails_the_start_naming_its_key() {
        Map<String, String> env = enabled(NONE, OTLP, NONE);
        env.put("OTEL_EXPORTER_OTLP_PROTOCOL", "grpc");
        env.put("OTEL_EXPORTER_OTLP_METRICS_ENDPOINT", endpoint + "/v1/metrics");
        EnvConfig config = EnvConfig.of(env, Map.of());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> HumboldtAutoConfigure.configure(config));

        assertTrue(e.getMessage().contains("OTEL_EXPORTER_OTLP_METRICS_ENDPOINT")
                && e.getMessage().contains("otel.exporter.otlp.metrics.endpoint"), e.getMessage());
    }

    @Test
    void a_header_grpc_cannot_carry_fails_the_start_naming_the_key() {
        Map<String, String> env = enabled(NONE, NONE, OTLP);
        env.put("OTEL_EXPORTER_OTLP_LOGS_PROTOCOL", "grpc");
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", endpoint);
        env.put("OTEL_EXPORTER_OTLP_HEADERS", "x team=core");
        EnvConfig config = EnvConfig.of(env, Map.of());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> HumboldtAutoConfigure.configure(config));

        assertTrue(e.getMessage().contains("OTEL_EXPORTER_OTLP_HEADERS"), e.getMessage());
    }

    @Test
    void the_grpc_exporters_are_released_for_a_checkpoint() {
        Map<String, String> env = enabled(OTLP, NONE, NONE);
        env.put("OTEL_EXPORTER_OTLP_PROTOCOL", "grpc");
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", endpoint);

        try (AutoConfiguredHumboldt h = HumboldtAutoConfigure.configure(EnvConfig.of(env, Map.of()))) {
            h.release();
            h.reopen();
            h.getTracerProvider().get("grpc").spanBuilder("after-reopen").startSpan().end();
            assertTrue(h.flush().join(20, TimeUnit.SECONDS).isSuccess());
        }

        assertEquals(List.of(TRACES + " x-team=null"), calls);
        assertTrue(Duration.ofMillis(deadlines.get(TRACES).getFirst()).compareTo(Duration.ofSeconds(10)) <= 0,
                "the default timeout, 10 s");
    }
}
