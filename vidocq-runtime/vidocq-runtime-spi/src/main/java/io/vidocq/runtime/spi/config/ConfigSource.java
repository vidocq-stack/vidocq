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

import java.util.Map;
import java.util.Set;

/**
 * A configuration source of the application, as {@link VidocqConfig#getConfigSources()} shows it: its name, its
 * ordinal and what it holds. Read-only, for an extension that says where a value comes from, such as the dev console,
 * or that compares two keys by the source that sets them.
 *
 * <p>Not a way to add a source: the runtime does not look for implementations (it did before 0.6.0). A source of an
 * application or of an extension is a MicroProfile {@code org.eclipse.microprofile.config.spi.ConfigSource}, found by
 * {@link java.util.ServiceLoader}.</p>
 *
 * <p>Ordinals are MicroProfile Config's:</p>
 * <ul>
 *   <li>450 — the properties given to the boot ({@link StartProperties})</li>
 *   <li>400 — system properties ({@code -Dkey=value})</li>
 *   <li>300 — environment variables</li>
 *   <li>250 — the external {@code vidocq.properties} of a deployment</li>
 *   <li>105 — {@code vidocq.properties} of the application</li>
 *   <li>100 — {@code application.properties} and {@code META-INF/microprofile-config.properties}</li>
 * </ul>
 */
public interface ConfigSource {

    /**
     * Source name, used for diagnostics.
     */
    String getName();

    /**
     * Source priority (higher wins).
     */
    int getOrdinal();

    /**
     * Raw value for a key, or {@code null} if unknown.
     */
    String getValue(String key);

    /**
     * Set of keys known by this source.
     */
    Set<String> getPropertyNames();

    /**
     * Read-only view of properties.
     *
     * <p>May be expensive for some sources.</p>
     */
    default Map<String, String> getProperties() {
        java.util.Map<String, String> map = new java.util.HashMap<>();
        for (String name : getPropertyNames()) {
            String v = getValue(name);
            if (v != null) {
                map.put(name, v);
            }
        }
        return java.util.Collections.unmodifiableMap(map);
    }

    /**
     * Alias for {@link #getOrdinal()}.
     */
    default int ordinal() {
        return getOrdinal();
    }
}
