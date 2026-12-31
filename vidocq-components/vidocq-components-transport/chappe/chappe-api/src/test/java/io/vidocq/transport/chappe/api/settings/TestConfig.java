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
package io.vidocq.transport.chappe.api.settings;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Settings as a runtime gives them to Chappe: written under names of its own, {@code vidocq.tls.cert} for
 * {@code tls.cert} and {@code vidocq.chappe.listener.admin.port} for {@code listener.admin.port}. The tests write the
 * keys under those names and read the messages with them: it is {@link ChappeSettings#name(String)} at work.
 */
final class TestConfig implements ChappeSettings {

    private static final String PREFIX = "vidocq.";
    private static final String LISTENER = "listener";
    private static final String WRITTEN_LISTENER = "vidocq.chappe.listener";

    private final Map<String, String> data;
    /** Whether {@link #data} holds environment variables, which a dotted key reaches by its upper-case form. */
    private final boolean environment;

    private TestConfig(Map<String, String> data, boolean environment) {
        this.data = data;
        this.environment = environment;
    }

    /** One flat set of values, by the names they are written under. */
    static TestConfig of(Map<String, String> data) {
        return new TestConfig(data, false);
    }

    /**
     * Environment variables: {@link #keys()} lists none of them, and a key finds its variable through
     * {@link #value(String)}, each character of its name that is neither a letter nor a digit turned into {@code _},
     * upper case.
     */
    static TestConfig ofEnvironment(Map<String, String> variables) {
        return new TestConfig(variables, true);
    }

    @Override
    public Optional<String> value(String key) {
        String written = name(key);
        String value = data.get(written);
        if (value == null && environment) {
            StringBuilder variable = new StringBuilder(written.length());
            written.chars().forEach(c -> variable.append(Character.isLetterOrDigit(c) ? (char) c : '_'));
            value = data.get(variable.toString().toUpperCase(Locale.ROOT));
        }
        return Optional.ofNullable(value);
    }

    @Override
    public Set<String> keys() {
        Set<String> keys = new LinkedHashSet<>();
        if (environment) {
            return keys;
        }
        for (String written : data.keySet()) {
            if (written.startsWith(WRITTEN_LISTENER)) {
                keys.add(LISTENER + written.substring(WRITTEN_LISTENER.length()));
            } else if (written.startsWith(PREFIX) && !written.startsWith(PREFIX + LISTENER)) {
                keys.add(written.substring(PREFIX.length()));
            }
        }
        return keys;
    }

    @Override
    public String name(String key) {
        return key.startsWith(LISTENER) ? WRITTEN_LISTENER + key.substring(LISTENER.length()) : PREFIX + key;
    }
}
