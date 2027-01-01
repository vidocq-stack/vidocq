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

import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * What a test launch sends over OTLP (BUG-20270101-51).
 *
 * <p>No collector runs for the tests: the OpenTelemetry dev service starts under {@code vidocq dev} only
 * ({@code devservice.in-tests = false}). The collector the application's files name, such as the
 * {@code otel.exporter.otlp.endpoint=http://localhost:4318} that {@code vidocq extension add telemetry-humboldt}
 * writes, is the one of the running application, so a test run that exported to it failed, and warned once per
 * signal at the end of {@code mvn test}. In a test launch, a signal that would go over OTLP is therefore turned off
 * unless the run itself asks for it: a source above the application's files (the environment, the system
 * properties, {@code @VidocqTest(properties)}) switches the SDK, names the endpoint, or names the signal's endpoint or
 * exporter. The dev services follow the same rule: a value of the application's files never decides for the run
 * ({@code DevServiceContext.property}).</p>
 */
final class TestLaunchExport {

    /**
     * The lowest ordinal of a source given to the run rather than packaged with the application: MicroProfile
     * Config's environment variables (300); the system properties (400) and the properties of the start (450) are
     * above. Every file of the application is below: {@code microprofile-config.properties} (100),
     * {@code vidocq.properties} (105), the file outside the application (250).
     */
    static final int RUN_ORDINAL = 300;

    private static final List<String> SIGNALS = List.of("TRACES", "METRICS", "LOGS");
    private static final String OTLP = "otlp";
    private static final String NONE = "none";

    private TestLaunchExport() {
    }

    /**
     * Turns off, in {@code env}, the OTLP export of each signal that the run does not ask for.
     *
     * @param env      the configuration in its environment form ({@code OTEL_TRACES_EXPORTER}), changed in place
     * @param explicit whether the run itself sets a key, given in its environment form
     * @return the signals turned off, in lower case, in the order traces, metrics, logs
     */
    static List<String> turnOffThePackagedCollector(Map<String, String> env, Predicate<String> explicit) {
        if (explicit.test("OTEL_SDK_DISABLED") || explicit.test("OTEL_EXPORTER_OTLP_ENDPOINT")) {
            return List.of();
        }
        List<String> off = new ArrayList<>();
        for (String signal : SIGNALS) {
            String exporterKey = "OTEL_" + signal + "_EXPORTER";
            String exporter = env.getOrDefault(exporterKey, OTLP).strip().toLowerCase(Locale.ROOT);
            if (OTLP.equals(exporter) && !explicit.test(exporterKey)
                    && !explicit.test("OTEL_EXPORTER_OTLP_" + signal + "_ENDPOINT")) {
                env.put(exporterKey, NONE);
                off.add(signal.toLowerCase(Locale.ROOT));
            }
        }
        return off;
    }

    /**
     * Whether a source of {@code config} given to the run ({@link #RUN_ORDINAL} and above) holds a key, asked in its
     * environment form ({@code OTEL_EXPORTER_OTLP_ENDPOINT}) and found in that form or in its property form
     * ({@code otel.exporter.otlp.endpoint}).
     */
    static Predicate<String> explicitIn(VidocqConfig config) {
        List<ConfigSource> run = new ArrayList<>();
        for (ConfigSource source : config.getConfigSources()) {
            if (source.getOrdinal() >= RUN_ORDINAL) {
                run.add(source);
            }
        }
        return key -> {
            String property = key.toLowerCase(Locale.ROOT).replace('_', '.');
            return run.stream().anyMatch(source -> source.getValue(property) != null || source.getValue(key) != null);
        };
    }
}
