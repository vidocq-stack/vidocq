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

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The settings of the OTLP/gRPC exporter builders, and what they refuse. */
class OtlpGrpcExporterBuilderTest {

    @Test
    void the_default_endpoint_is_the_collector_grpc_port_on_localhost() {
        assertEquals("http://localhost:4317", OtlpGrpcSpanExporter.builder().build().endpoint().toString());
        assertEquals("http://localhost:4317", OtlpGrpcMetricExporter.builder().build().endpoint().toString());
        assertEquals("http://localhost:4317", OtlpGrpcLogExporter.builder().build().endpoint().toString());
    }

    @Test
    void a_trailing_slash_is_accepted() {
        assertEquals("https://collector:4317",
                OtlpGrpcSpanExporter.builder().setEndpoint("https://collector:4317/").build().endpoint().toString());
    }

    @Test
    void an_endpoint_with_a_path_or_another_scheme_is_refused() {
        var builder = OtlpGrpcSpanExporter.builder();

        IllegalArgumentException path = assertThrows(IllegalArgumentException.class,
                () -> builder.setEndpoint("http://collector:4317/v1/traces"));
        assertThrows(IllegalArgumentException.class, () -> builder.setEndpoint("grpc://collector:4317"));
        assertThrows(IllegalArgumentException.class, () -> builder.setEndpoint("not a uri"));

        assertTrue(path.getMessage().contains("http://collector:4317 carries a path"), path.getMessage());
        assertFalse(path.getMessage().contains("/v1/traces"), path.getMessage());
    }

    private static final String SECRET = "s3cr3t";

    /** What the builder says when it refuses {@code endpoint}; no message of the chain holds {@link #SECRET}. */
    private static String refusal(String endpoint) {
        var builder = OtlpGrpcSpanExporter.builder();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> builder.setEndpoint(endpoint));
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = String.valueOf(t.getMessage());
            assertFalse(message.contains(SECRET), message);
        }
        return e.getMessage();
    }

    @Test
    void an_endpoint_with_user_information_is_refused_naming_only_its_scheme_host_and_port() {
        String message = refusal("http://otlp:" + SECRET + "@collector:4317");

        assertTrue(message.contains("http://collector:4317 carries user information"), message);
        assertFalse(message.contains("otlp:"), message);
    }

    @Test
    void a_query_a_fragment_or_an_unparsable_endpoint_is_refused_without_its_value() {
        assertTrue(refusal("https://collector:4317?token=" + SECRET)
                .contains("https://collector:4317 carries a query"));
        assertTrue(refusal("https://collector:4317#" + SECRET).contains("carries a fragment"));
        assertTrue(refusal("http://otlp:" + SECRET + "@collector:4317/v1").contains("user information"));
        assertTrue(refusal("http://otlp " + SECRET + "@collector:4317").contains("not a URI"));
        assertTrue(refusal("grpc://otlp:" + SECRET + "@collector:4317").contains("not an http or https URL"));
        assertTrue(refusal("http://otlp:" + SECRET + "@bad_host:4317").contains("names no host"));
    }

    @Test
    void an_ipv6_endpoint_is_named_with_its_brackets() {
        assertTrue(refusal("http://otlp:" + SECRET + "@[::1]:4317").contains("http://[::1]:4317 carries user"));
        assertEquals("http://[::1]:4317",
                OtlpGrpcSpanExporter.builder().setEndpoint("http://[::1]:4317").build().endpoint().toString());
    }

    @Test
    void a_header_that_cannot_be_grpc_metadata_is_refused() {
        var builder = OtlpGrpcLogExporter.builder();

        assertThrows(IllegalArgumentException.class, () -> builder.addHeader("x team", "core"));
        assertThrows(IllegalArgumentException.class, () -> builder.addHeader("x-team", "café"));
        assertThrows(IllegalArgumentException.class, () -> builder.addHeader("te", "trailers"));
    }

    @Test
    void null_and_non_positive_values_are_ignored() {
        OtlpGrpcMetricExporter exporter = OtlpGrpcMetricExporter.builder()
                .addHeader(null, "v")
                .addHeader("k", null)
                .setTimeout(null)
                .setTimeout(Duration.ZERO)
                .setConnectTimeout(Duration.ofSeconds(-1))
                .setMaxRetries(-1)
                .setSslContext(null)
                .build();

        assertEquals("http://localhost:4317", exporter.endpoint().toString());
    }
}
