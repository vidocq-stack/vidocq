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

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** OTLP/gRPC over TLS: an {@code https://} endpoint negotiates HTTP/2 by ALPN and checks the certificate. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class OtlpGrpcTlsTest {

    private static TestTls tls;

    @BeforeAll
    static void certificates() throws Exception {
        tls = TestTls.selfSigned();
    }

    @Test
    void an_https_endpoint_exports_over_tls_with_the_trusted_context() throws Exception {
        try (OtlpGrpcReceiver receiver = OtlpGrpcReceiver.tls(tls.server)) {
            OtlpGrpcSpanExporter spans = OtlpGrpcSpanExporter.builder()
                    .setEndpoint(receiver.endpoint())
                    .setSslContext(tls.client)
                    .addHeader("authorization", "Bearer tls")
                    .build();

            assertTrue(spans.export(TestData.spans()).join(20, TimeUnit.SECONDS).isSuccess());

            OtlpGrpcReceiver.Call call = receiver.take();
            assertEquals(OtlpGrpcReceiver.TRACES, call.path());
            assertEquals("Bearer tls", call.authorization());
            assertEquals(HexFormat.of().formatHex(OtlpProtoSpanEncoder.encode(TestData.spans())), call.message());
            spans.shutdown().join(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void an_untrusted_certificate_fails_the_export() {
        try (OtlpGrpcReceiver receiver = OtlpGrpcReceiver.tls(tls.server)) {
            // The JVM's default trust store does not hold the self-signed certificate.
            OtlpGrpcLogExporter logs = OtlpGrpcLogExporter.builder()
                    .setEndpoint(receiver.endpoint())
                    .setMaxRetries(0)
                    .setTimeout(Duration.ofSeconds(5))
                    .build();

            assertFalse(logs.export(TestData.logs()).join(20, TimeUnit.SECONDS).isSuccess());
            assertEquals(0, receiver.pending());
            logs.shutdown().join(10, TimeUnit.SECONDS);
        }
    }
}
