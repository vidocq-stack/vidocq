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
package io.vidocq.runtime.extensions.essentials.devconsole;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * The configuration keys the {@code config} panel overrode in this JVM: each is a system property, which both
 * configuration engines read above every file, and which a dev reload in the same JVM keeps. The first override of a
 * key remembers what the property held before, the value of a launch {@code -D} or nothing, so that a reset puts the
 * launch back however many overrides came in between.
 *
 * <p>Like {@link ConsoleMemory}, one instance, {@link #JVM}, outlives every boot: this module stays in the boot layer.
 * It holds strings only. Nothing drops an override but a reset: a new JVM, which {@code vidocq:dev} starts on a change
 * of the dependencies or with {@code vidocq.dev.hotReload=false}, starts without any.
 */
final class ConfigOverrides {

    /** The overrides of this JVM, over its system properties. */
    static final ConfigOverrides JVM = new ConfigOverrides(System::getProperties);

    private final Supplier<Properties> properties;
    /** What each overridden key's property held before its first override: empty when it held nothing. */
    private final Map<String, Optional<String>> before = new TreeMap<>();

    /** @param properties the system properties, read at each call: {@link System#setProperties} may replace them */
    ConfigOverrides(Supplier<Properties> properties) {
        this.properties = properties;
    }

    /**
     * Sets {@code key} to {@code value}, remembering what it held the first time.
     *
     * @param key   the configuration key, the name of the system property
     * @param value its new value
     */
    synchronized void set(String key, String value) {
        Properties current = properties.get();
        before.computeIfAbsent(key, k -> Optional.ofNullable(current.getProperty(k)));
        current.setProperty(key, value);
    }

    /**
     * Puts back what {@code key} held before its first override: the launch's value, or no property.
     *
     * @param key the configuration key
     * @return {@code false}, and nothing changed, when the key is not overridden
     */
    synchronized boolean reset(String key) {
        if (!before.containsKey(key)) {
            return false;
        }
        // never null: each key holds Optional.ofNullable of the property it replaced
        Optional<String> held = before.remove(key);
        Properties current = properties.get();
        if (held.isPresent()) {
            current.setProperty(key, held.get());
        } else {
            current.remove(key);
        }
        return true;
    }

    /** The value the property of {@code key} holds now, {@code null} for none. */
    String current(String key) {
        return properties.get().getProperty(key);
    }

    /** Whether {@code key} is overridden. */
    synchronized boolean contains(String key) {
        return before.containsKey(key);
    }

    /** The overridden keys, sorted. */
    synchronized List<String> keys() {
        return List.copyOf(before.keySet());
    }
}
