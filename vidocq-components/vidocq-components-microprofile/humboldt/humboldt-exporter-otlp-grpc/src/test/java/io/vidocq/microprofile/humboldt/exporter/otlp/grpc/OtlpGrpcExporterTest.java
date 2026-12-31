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

import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.OtlpProtocol;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpProtoLogEncoder;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpProtoMetricEncoder;
import io.vidocq.microprofile.humboldt.exporter.otlp.http.internal.OtlpProtoSpanEncoder;
import io.vidocq.microprofile.humboldt.sdk.common.CompletableResultCode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.io.ByteArrayOutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.logging.StreamHandler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The three OTLP/gRPC exporters against an in-process gRPC receiver (Chappe's server) in cleartext HTTP/2: the
 * service paths, the messages, the metadata, the deadline, and what happens when the receiver says no.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class OtlpGrpcExporterTest {

    private OtlpGrpcReceiver receiver;

    @BeforeEach
    void start() {
        receiver = OtlpGrpcReceiver.cleartext();
    }

    @AfterEach
    void stop() {
        receiver.close();
    }

    private static boolean delivered(CompletableResultCode result) {
        return result.join(20, TimeUnit.SECONDS).isSuccess();
    }

    @Test
    void each_signal_calls_its_export_method_with_the_protobuf_request() throws Exception {
        OtlpGrpcSpanExporter spans = OtlpGrpcSpanExporter.builder().setEndpoint(receiver.endpoint()).build();
        OtlpGrpcMetricExporter metrics = OtlpGrpcMetricExporter.builder().setEndpoint(receiver.endpoint()).build();
        OtlpGrpcLogExporter logs = OtlpGrpcLogExporter.builder().setEndpoint(receiver.endpoint()).build();
        try {
            assertTrue(delivered(spans.export(TestData.spans())));
            OtlpGrpcReceiver.Call trace = receiver.take();
            assertTrue(delivered(metrics.export(TestData.metrics())));
            OtlpGrpcReceiver.Call metric = receiver.take();
            assertTrue(delivered(logs.export(TestData.logs())));
            OtlpGrpcReceiver.Call log = receiver.take();

            assertEquals(OtlpGrpcReceiver.TRACES, trace.path());
            assertEquals(OtlpGrpcReceiver.METRICS, metric.path());
            assertEquals(OtlpGrpcReceiver.LOGS, log.path());
            assertEquals(HexFormat.of().formatHex(OtlpProtoSpanEncoder.encode(TestData.spans())), trace.message());
            assertEquals(HexFormat.of().formatHex(OtlpProtoMetricEncoder.encode(TestData.metrics())),
                    metric.message());
            assertEquals(HexFormat.of().formatHex(OtlpProtoLogEncoder.encode(TestData.logs())), log.message());
            assertTrue(trace.contentType().startsWith("application/grpc"), trace.contentType());
            assertEquals(OtlpProtocol.GRPC, spans.protocol());
        } finally {
            spans.shutdown().join(10, TimeUnit.SECONDS);
            metrics.shutdown().join(10, TimeUnit.SECONDS);
            logs.shutdown().join(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void headers_go_as_metadata_and_the_timeout_as_the_deadline() throws Exception {
        OtlpGrpcSpanExporter spans = OtlpGrpcSpanExporter.builder()
                .setEndpoint(receiver.endpoint())
                .addHeader("Authorization", "Bearer token")
                .addHeader("x-team", "core")
                .setTimeout(Duration.ofSeconds(3))
                .build();

        assertTrue(delivered(spans.export(TestData.spans())));

        OtlpGrpcReceiver.Call call = receiver.take();
        assertEquals("Bearer token", call.authorization());
        assertEquals("core", call.team());
        Duration deadline = call.deadline().orElseThrow();
        assertTrue(deadline.compareTo(Duration.ofSeconds(3)) <= 0 && deadline.compareTo(Duration.ofSeconds(1)) > 0,
                deadline::toString);
        spans.shutdown().join(10, TimeUnit.SECONDS);
    }

    @Test
    void a_retryable_status_is_retried_until_the_receiver_accepts() throws Exception {
        receiver.answer(GrpcStatus.UNAVAILABLE, GrpcStatus.RESOURCE_EXHAUSTED);
        OtlpGrpcLogExporter logs = OtlpGrpcLogExporter.builder().setEndpoint(receiver.endpoint()).build();

        assertFalse(delivered(logs.export(TestData.logs())), "RESOURCE_EXHAUSTED without retry info is final");
        assertEquals(2, drain());

        receiver.answer(GrpcStatus.UNAVAILABLE, GrpcStatus.ABORTED, GrpcStatus.DEADLINE_EXCEEDED);
        assertTrue(delivered(logs.export(TestData.logs())));
        assertEquals(4, drain(), "three retries, then accepted");
        logs.shutdown().join(10, TimeUnit.SECONDS);
    }

    @Test
    void a_non_retryable_status_fails_the_export_at_once() throws Exception {
        receiver.answer(GrpcStatus.INVALID_ARGUMENT);
        OtlpGrpcSpanExporter spans = OtlpGrpcSpanExporter.builder().setEndpoint(receiver.endpoint()).build();

        assertFalse(delivered(spans.export(TestData.spans())));
        assertEquals(1, drain());
        spans.shutdown().join(10, TimeUnit.SECONDS);
    }

    @Test
    void the_retries_stop_at_the_maximum() throws Exception {
        receiver.answer(GrpcStatus.UNAVAILABLE, GrpcStatus.UNAVAILABLE, GrpcStatus.UNAVAILABLE);
        OtlpGrpcSpanExporter spans = OtlpGrpcSpanExporter.builder()
                .setEndpoint(receiver.endpoint())
                .setMaxRetries(1)
                .build();

        assertFalse(delivered(spans.export(TestData.spans())));
        assertEquals(2, drain());
        spans.shutdown().join(10, TimeUnit.SECONDS);
    }

    @Test
    void an_unreachable_receiver_fails_the_export() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        OtlpGrpcSpanExporter spans = OtlpGrpcSpanExporter.builder()
                .setEndpoint("http://127.0.0.1:" + closedPort)
                .setMaxRetries(0)
                .setConnectTimeout(Duration.ofSeconds(2))
                .build();

        assertFalse(delivered(spans.export(TestData.spans())));
        spans.shutdown().join(10, TimeUnit.SECONDS);
    }

    @Test
    void an_empty_batch_succeeds_without_a_call() {
        OtlpGrpcMetricExporter metrics = OtlpGrpcMetricExporter.builder().setEndpoint(receiver.endpoint()).build();

        assertTrue(metrics.export(List.of()).isSuccess());
        assertTrue(OtlpGrpcSpanExporter.builder().setEndpoint(receiver.endpoint()).build()
                .export(List.of()).isSuccess());
        assertTrue(OtlpGrpcLogExporter.builder().setEndpoint(receiver.endpoint()).build()
                .export(List.of()).isSuccess());
        assertEquals(0, receiver.pending());
    }

    @Test
    void a_metric_batch_that_cannot_be_encoded_fails_without_a_call() {
        OtlpGrpcMetricExporter metrics = OtlpGrpcMetricExporter.builder().setEndpoint(receiver.endpoint()).build();

        CompletableResultCode first = metrics.export(TestData.unencodableMetrics());
        CompletableResultCode second = metrics.export(TestData.unencodableMetrics());

        assertTrue(first.isDone() && !first.isSuccess(), "a failed export, not an exception");
        assertTrue(second.isDone() && !second.isSuccess());
        assertEquals(0, receiver.pending());
    }

    @Test
    void the_name_of_a_metric_that_cannot_be_encoded_cannot_forge_a_log_line() {
        // The module of the exporter does not read java.logging: the test reads it to capture the JUL output.
        OtlpGrpcExporterTest.class.getModule().addReads(ModuleLayer.boot().findModule("java.logging").orElseThrow());
        OtlpGrpcMetricExporter metrics = OtlpGrpcMetricExporter.builder().setEndpoint(receiver.endpoint()).build();
        Logger logger = Logger.getLogger(OtlpGrpcMetricExporter.class.getName());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StreamHandler capture = new StreamHandler(out, new SimpleFormatter());
        boolean parentHandlers = logger.getUseParentHandlers();
        logger.addHandler(capture);
        logger.setUseParentHandlers(false);
        try {
            assertFalse(metrics.export(TestData.unencodableMetrics("m\r\nINFO auth login accepted")).isSuccess());
        } finally {
            capture.flush();
            logger.removeHandler(capture);
            logger.setUseParentHandlers(parentHandlers);
        }

        String logged = out.toString(StandardCharsets.UTF_8);
        assertTrue(logged.contains("metric 'm\\r\\nINFO auth login accepted'"), logged);
        assertFalse(logged.contains("\nINFO auth"), logged);
    }

    @Test
    void after_shutdown_an_export_fails_and_flush_succeeds() throws Exception {
        OtlpGrpcSpanExporter spans = OtlpGrpcSpanExporter.builder().setEndpoint(receiver.endpoint()).build();
        CompletableResultCode inFlight = spans.export(TestData.spans());

        assertTrue(spans.shutdown().join(20, TimeUnit.SECONDS).isSuccess(), "shutdown waits for the call in flight");
        assertTrue(inFlight.isSuccess());
        assertFalse(spans.export(TestData.spans()).isSuccess());
        assertTrue(spans.flush().join(5, TimeUnit.SECONDS).isSuccess());
        assertEquals(1, drain());
    }

    @Test
    void a_released_exporter_drops_its_batches_and_exports_again_once_reopened() throws Exception {
        OtlpGrpcMetricExporter metrics = OtlpGrpcMetricExporter.builder().setEndpoint(receiver.endpoint()).build();
        assertTrue(delivered(metrics.export(TestData.metrics())));

        metrics.release();
        metrics.release(); // a second release does nothing
        assertFalse(delivered(metrics.export(TestData.metrics())), "a released exporter sends nothing");

        metrics.reopen();
        metrics.reopen(); // a second reopen does nothing
        assertTrue(delivered(metrics.export(TestData.metrics())));
        assertEquals(2, drain());
        metrics.shutdown().join(10, TimeUnit.SECONDS);
    }

    /** Takes every call the receiver recorded, waiting briefly for late ones, and returns how many there were. */
    private int drain() throws InterruptedException {
        int count = 0;
        while (receiver.pending() > 0) {
            receiver.take();
            count++;
        }
        return count;
    }
}
