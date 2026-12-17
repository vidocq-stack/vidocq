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
package io.vidocq.runtime.spi.config;

import java.util.List;
import java.util.Optional;

/**
 * The configuration of the application, as an extension reads it.
 *
 * <p>It is a facade over the MicroProfile {@code Config} of the application, which Ravel builds and the runtime always
 * brings (Vidocq/vidocq#925): the sources and their ordinals, the profiles, the property expressions, the conversions
 * and the lists are MicroProfile Config's, and {@code ConfigProvider.getConfig()} gives the same values. An extension
 * that reads this interface does not depend on MicroProfile.</p>
 *
 * <p>A key whose value is empty has no value.</p>
 */
public interface VidocqConfig {

    /**
     * Retrieves the value of a property, its MicroProfile Config property expressions ({@code ${key}},
     * {@code ${key:default}}) expanded; empty when no source has the key, or when an expression without a default
     * names a key that has no value. {@code mp.config.property.expressions.enabled=false} turns the expansion off.
     */
    Optional<String> getValue(String key);

    /**
     * Retrieves a typed value: any type MicroProfile Config converts (its built-in converters, an enum, a class with
     * a {@code of}, {@code valueOf} or {@code parse} method or a constructor of a {@code String}, a converter of the
     * application), and {@link java.nio.file.Path}. A {@code Boolean} is {@code true} for {@code true}, {@code 1},
     * {@code yes}, {@code y} and {@code on}, in any case, and {@code false} for anything else.
     *
     * @throws IllegalArgumentException when the value is not of {@code type}, or nothing converts to it: the message
     *         names the key, never the value
     */
    <T> Optional<T> getValue(String key, Class<T> type);

    /**
     * Retrieves a typed value with a default value.
     */
    default <T> T getValue(String key, Class<T> type, T defaultValue) {
        return getValue(key, type).orElse(defaultValue);
    }

    /**
     * Retrieves a list of typed values.
     *
     * <p>Values are comma-separated; use {@code \,} to escape a comma. An empty item is dropped: {@code a,,b,} is
     * {@code [a, b]}.</p>
     */
    <T> List<T> getValues(String key, Class<T> elementType);

    /**
     * All known keys across all sources.
     */
    Iterable<String> getPropertyNames();

    /**
     * The configuration sources, sorted by descending ordinal: a read-only view of each MicroProfile source. Under a
     * profile, a source is there twice, the first time for its {@code %<profile>.} keys, one ordinal higher.
     */
    Iterable<ConfigSource> getConfigSources();

    /**
     * The active configuration profile, {@code dev} for instance: {@code vidocq.profile}, else
     * {@code mp.config.profile}; empty when none is set. Under a profile, each source is asked for
     * {@code %<profile>.<key>} before {@code <key>} (MicroProfile Config 3.1 "Config Profile"): a profiled key wins over
     * the plain key of its own source, and the ordinals still order the sources.
     *
     * <p>The default reads both keys through {@link #getValue(String)}; the runtime's implementation reads them as the
     * sources hold them.</p>
     */
    default Optional<String> activeProfile() {
        return getValue("vidocq.profile")
                .or(() -> getValue("mp.config.profile"))
                .map(String::strip)
                .filter(profile -> !profile.isEmpty());
    }
}
