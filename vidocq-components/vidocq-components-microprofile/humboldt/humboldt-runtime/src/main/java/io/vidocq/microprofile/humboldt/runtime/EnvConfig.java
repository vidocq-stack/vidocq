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

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Env vars + system properties configuration reader.
 *
 * <p>OTel convention: the env key is in {@code SCREAMING_SNAKE_CASE}, the
 * system property key is the {@code lower.dot.case} equivalent. Example:
 * {@code OTEL_SERVICE_NAME} ↔ {@code otel.service.name}. A system property
 * wins over the env var: MicroProfile Telemetry configures OpenTelemetry by
 * MicroProfile Config, whose system properties have the ordinal 400 and env
 * vars 300 ("Default ConfigSources"); the OpenTelemetry autoconfigure
 * extension has the same order. A blank value counts as absent.</p>
 *
 * <p>Backed by default on {@link System#getenv()} and
 * {@link System#getProperties()}, but can be instantiated with a custom map
 * for tests (see {@link #of(Map, Map)}).</p>
 */
public final class EnvConfig {

    private final UnaryOperator<String> envLookup;
    private final UnaryOperator<String> propLookup;

    private EnvConfig(UnaryOperator<String> envLookup, UnaryOperator<String> propLookup) {
        this.envLookup = envLookup;
        this.propLookup = propLookup;
    }

    public static EnvConfig system() {
        return new EnvConfig(System::getenv, System::getProperty);
    }

    public static EnvConfig of(Map<String, String> env, Map<String, String> props) {
        return new EnvConfig(env::get, props::get);
    }

    /**
     * @param envKey key in SCREAMING_SNAKE_CASE (e.g. {@code OTEL_SERVICE_NAME})
     * @return the resolved value (prop &gt; env), trimmed, or empty if absent
     */
    public Optional<String> get(String envKey) {
        String fromProp = propLookup.apply(envToProp(envKey));
        if (fromProp != null && !fromProp.isBlank()) {
            return Optional.of(fromProp.strip());
        }
        String fromEnv = envLookup.apply(envKey);
        if (fromEnv != null && !fromEnv.isBlank()) {
            return Optional.of(fromEnv.strip());
        }
        return Optional.empty();
    }

    public String getOrDefault(String envKey, String def) {
        return get(envKey).orElse(def);
    }

    public boolean getBoolean(String envKey, boolean def) {
        return get(envKey).map(v -> v.equalsIgnoreCase("true") || v.equals("1")).orElse(def);
    }

    public long getLong(String envKey, long def) {
        return get(envKey).map(v -> {
            try { return Long.parseLong(v); }
            catch (NumberFormatException _) { return def; }
        }).orElse(def);
    }

    public double getDouble(String envKey, double def) {
        return get(envKey).map(v -> {
            try { return Double.parseDouble(v); }
            catch (NumberFormatException _) { return def; }
        }).orElse(def);
    }

    /**
     * @return {@code OTEL_SERVICE_NAME} → {@code otel.service.name}
     */
    static String envToProp(String envKey) {
        return envKey.toLowerCase(Locale.ROOT).replace('_', '.');
    }
}
