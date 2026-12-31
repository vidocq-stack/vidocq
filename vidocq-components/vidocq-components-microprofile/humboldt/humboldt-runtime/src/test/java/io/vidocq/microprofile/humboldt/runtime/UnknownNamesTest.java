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

import io.vidocq.microprofile.humboldt.sdk.log.bridge.HumboldtJulHandler;
import io.vidocq.microprofile.humboldt.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An exporter or sampler name Humboldt does not know is said at start, with its key and the accepted values, and the
 * default applies: OpenTelemetry, "Enum", an unrecognized value generates a warning and the setting is ignored
 * (BUG-20261205-68).
 */
class UnknownNamesTest {

    private static final Logger LOG = Logger.getLogger(HumboldtAutoConfigure.class.getName());
    private static final String NONE = "none";

    private final List<String> warnings = new CopyOnWriteArrayList<>();
    private final Handler recorder = new Handler() {
        @Override
        public void publish(LogRecord logRecord) {
            if (logRecord.getLevel().intValue() >= Level.WARNING.intValue()) {
                warnings.add(logRecord.getMessage());
            }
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
    void recordWarnings() {
        LOG.addHandler(recorder);
    }

    @AfterEach
    void removeHandlers() {
        LOG.removeHandler(recorder);
        Logger root = Logger.getLogger("");
        for (Handler handler : root.getHandlers()) {
            if (handler instanceof HumboldtJulHandler) root.removeHandler(handler);
        }
    }

    /** Nothing is exported, but for {@code key}; the endpoint is a port nothing listens on. */
    private static EnvConfig with(String key, String value) {
        Map<String, String> env = new HashMap<>(Map.of("OTEL_SDK_DISABLED", "false", "OTEL_TRACES_EXPORTER", NONE,
                "OTEL_METRICS_EXPORTER", NONE, "OTEL_LOGS_EXPORTER", NONE,
                "OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:9"));
        env.put(key, value);
        return EnvConfig.of(env, Map.of());
    }

    private static void configure(String key, String value) {
        HumboldtAutoConfigure.configure(with(key, value)).close();
    }

    private void assertOneWarningSays(String expected) {
        assertEquals(List.of(expected), warnings);
    }

    @Test
    void an_unknown_traces_exporter_is_said_and_otlp_applies() {
        try (AutoConfiguredHumboldt humboldt =
                     HumboldtAutoConfigure.configure(with("OTEL_TRACES_EXPORTER", "jaeger"))) {
            assertEquals(1, humboldt.releasables().size(), "the OTLP exporter");
        }

        assertOneWarningSays("OTEL_TRACES_EXPORTER (otel.traces.exporter): unknown value 'jaeger', ignored: otlp"
                + " applies. Accepted values: otlp, none, in-memory, logging");
    }

    @Test
    void an_unknown_metrics_or_logs_exporter_is_said() {
        configure("OTEL_LOGS_EXPORTER", "console");
        assertOneWarningSays("OTEL_LOGS_EXPORTER (otel.logs.exporter): unknown value 'console', ignored: otlp"
                + " applies. Accepted values: otlp, none, in-memory, logging");

        warnings.clear();
        configure("OTEL_METRICS_EXPORTER", "prometheus");
        assertOneWarningSays("OTEL_METRICS_EXPORTER (otel.metrics.exporter): unknown value 'prometheus', ignored: otlp"
                + " applies. Accepted values: otlp, none, in-memory, logging");
    }

    @Test
    void an_unknown_sampler_is_said_and_the_default_applies() {
        configure("OTEL_TRACES_SAMPLER", "always-off");

        assertOneWarningSays("OTEL_TRACES_SAMPLER (otel.traces.sampler): unknown value 'always-off', ignored:"
                + " parentbased_always_on applies. Accepted values: always_on, always_off, traceidratio,"
                + " parentbased_always_on, parentbased_always_off, parentbased_traceidratio");
    }

    @Test
    void the_name_of_a_sampler_the_caller_provides_is_not_unknown() {
        HumboldtAutoConfigure.configure(with("OTEL_TRACES_SAMPLER", "mine"), List.of(), Sampler.alwaysOff()).close();

        assertTrue(warnings.isEmpty(), warnings::toString);
    }

    @Test
    void the_known_names_are_not_warned_about() {
        for (String exporter : List.of("otlp", NONE, "in-memory", "logging")) {
            configure("OTEL_TRACES_EXPORTER", exporter);
            configure("OTEL_METRICS_EXPORTER", exporter);
            configure("OTEL_LOGS_EXPORTER", exporter);
        }
        for (String sampler : List.of("always_on", "always_off", "traceidratio", "parentbased_always_on",
                "parentbased_always_off", "parentbased_traceidratio")) {
            configure("OTEL_TRACES_SAMPLER", sampler);
        }

        assertTrue(warnings.isEmpty(), warnings::toString);
    }
}
