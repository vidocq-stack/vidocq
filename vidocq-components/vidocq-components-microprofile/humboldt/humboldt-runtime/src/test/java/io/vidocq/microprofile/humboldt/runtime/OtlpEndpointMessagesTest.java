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

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A start refused for its OTLP endpoint names the key and the scheme, host and port of the endpoint, never the value
 * configured: it may carry a password.
 */
class OtlpEndpointMessagesTest {

    private static final String SECRET = "s3cr3t";
    private static final String OTLP = "otlp";
    private static final String NONE = "none";

    private static Map<String, String> tracesOver(String protocol, String endpoint) {
        Map<String, String> env = new HashMap<>();
        env.put("OTEL_SDK_DISABLED", "false");
        env.put("OTEL_TRACES_EXPORTER", OTLP);
        env.put("OTEL_METRICS_EXPORTER", NONE);
        env.put("OTEL_LOGS_EXPORTER", NONE);
        env.put("OTEL_EXPORTER_OTLP_PROTOCOL", protocol);
        env.put("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", endpoint);
        return env;
    }

    /** The message of the start failure; no message of its chain holds {@link #SECRET}. */
    private static String refusal(String protocol, String endpoint) {
        EnvConfig config = EnvConfig.of(tracesOver(protocol, endpoint), Map.of());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> HumboldtAutoConfigure.configure(config));
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = String.valueOf(t.getMessage());
            assertFalse(message.contains(SECRET), message);
        }
        assertTrue(e.getMessage().startsWith("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT (otel.exporter.otlp.traces.endpoint)"),
                e.getMessage());
        return e.getMessage();
    }

    @Test
    void a_grpc_endpoint_with_user_information_is_refused_without_its_password() {
        String message = refusal("grpc", "http://otlp:" + SECRET + "@collector:4317");

        assertTrue(message.contains("http://collector:4317 carries user information"), message);
    }

    @Test
    void a_grpc_endpoint_that_is_not_a_uri_is_refused_without_its_value() {
        assertTrue(refusal("grpc", "http://otlp " + SECRET + "@collector:4317").contains("not a URI"));
    }

    @Test
    void an_http_endpoint_that_is_not_a_uri_is_refused_without_its_value() {
        assertTrue(refusal("http/protobuf", "http://otlp " + SECRET + "@collector:4318/v1/traces")
                .contains("not a URI"));
    }

    @Test
    void an_http_endpoint_of_another_scheme_is_refused_at_the_start_without_its_value() {
        assertTrue(refusal("http/json", "ftp://otlp:" + SECRET + "@collector:4318/v1/traces")
                .contains("not an http or https URL"));
        assertTrue(refusal("http/json", "http:/" + SECRET + "/v1/traces").contains("names no host"));
    }
}
