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
package io.vidocq.runtime.extensions.microprofile.humboldt;

import io.opentelemetry.api.GlobalOpenTelemetry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the extension reads and says when the application starts (BUG-20261205-68). */
class HumboldtStartTest {

    private static final Logger LOG = Logger.getLogger(HumboldtExtension.class.getName());
    private static final String NONE = "none";

    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final Handler recorder = new Handler() {
        @Override
        public void publish(LogRecord logRecord) {
            messages.add(logRecord.getMessage());
        }

        @Override
        public void flush() {
            // nothing buffered
        }

        @Override
        public void close() {
            // nothing to close
        }
    };

    @BeforeEach
    void recordMessages() {
        GlobalOpenTelemetry.resetForTest();
        LOG.addHandler(recorder);
    }

    @AfterEach
    void stopRecording() {
        LOG.removeHandler(recorder);
        GlobalOpenTelemetry.resetForTest();
    }

    /** A configuration that holds {@code properties} and nothing else. */
    private static io.vidocq.runtime.spi.config.VidocqConfig config(Map<String, String> properties) {
        return new io.vidocq.runtime.spi.config.VidocqConfig() {
            @Override
            public Optional<String> getValue(String key) {
                return Optional.ofNullable(properties.get(key));
            }

            @Override
            public <T> Optional<T> getValue(String key, Class<T> type) {
                return getValue(key).map(type::cast);
            }

            @Override
            public <T> java.util.List<T> getValues(String key, Class<T> elementType) {
                return java.util.List.of();
            }

            @Override
            public Iterable<String> getPropertyNames() {
                return properties.keySet();
            }

            @Override
            public Iterable<io.vidocq.runtime.spi.config.ConfigSource> getConfigSources() {
                return java.util.List.of();
            }
        };
    }

    /** Whether a start with {@code properties} says that the pipeline is active. */
    private boolean saysThePipelineIsActive(Map<String, String> properties) {
        HumboldtExtension extension = new HumboldtExtension();
        extension.configure(config(properties));
        extension.onStart(null);
        extension.onStop();
        return messages.stream().anyMatch(message -> message.contains("pipeline active"));
    }

    @Test
    void aDisabledSdkIsNotSaidActive() {
        assertFalse(saysThePipelineIsActive(Map.of("otel.sdk.disabled", "true")), messages::toString);
        assertFalse(saysThePipelineIsActive(Map.of()), "disabled by default: " + messages);
    }

    @Test
    void anEnabledSdkIsSaidActive() {
        assertTrue(saysThePipelineIsActive(Map.of("otel.sdk.disabled", "false", "otel.traces.exporter", NONE,
                "otel.metrics.exporter", NONE, "otel.logs.exporter", NONE)), messages::toString);
    }

    /**
     * The Vidocq configuration answers the property form with the system property, then the environment variable, then
     * the file (MicroProfile Config 3.1, "Default ConfigSources"); the environment form does not replace its answer.
     */
    @Test
    void theSystemPropertyWinsOverTheEnvironmentVariable() {
        Map<String, String> vidocq = Map.of("otel.service.name", "from -D", "OTEL_SERVICE_NAME", "from the environment",
                "OTEL_TRACES_SAMPLER", "always_off");

        Map<String, String> env = HumboldtExtension.bridgeFromVidocqConfig(key -> Optional.ofNullable(vidocq.get(key)));

        assertEquals("from -D", env.get("OTEL_SERVICE_NAME"));
        assertEquals("always_off", env.get("OTEL_TRACES_SAMPLER"), "the environment form alone");
    }

    /** A start refused for its collector says where it is, not the password its URL carries. */
    @Test
    void aGrpcEndpointWithAPasswordFailsTheStartWithoutIt() {
        Map<String, String> properties = Map.of("otel.sdk.disabled", "false", "otel.traces.exporter", "otlp",
                "otel.metrics.exporter", NONE, "otel.logs.exporter", NONE, "otel.exporter.otlp.protocol", "grpc",
                "otel.exporter.otlp.endpoint", "http://otlp:s3cr3t@collector:4317");
        HumboldtExtension extension = new HumboldtExtension();
        extension.configure(config(properties));

        RuntimeException e = assertThrows(RuntimeException.class, () -> extension.onStart(null));

        assertTrue(e.getMessage().contains("http://collector:4317"), e.getMessage());
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = String.valueOf(t.getMessage());
            assertFalse(message.contains("s3cr3t"), message);
        }
        assertTrue(messages.stream().noneMatch(message -> message.contains("s3cr3t")), messages::toString);
    }
}
