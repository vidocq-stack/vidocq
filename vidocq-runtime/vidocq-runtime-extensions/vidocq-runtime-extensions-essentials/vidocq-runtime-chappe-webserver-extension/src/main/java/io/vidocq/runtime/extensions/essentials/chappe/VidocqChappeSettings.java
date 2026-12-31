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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.transport.chappe.api.settings.ChappeSettings;
import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * The settings of Chappe, read from the configuration of the application: Chappe asks for a key without a prefix,
 * {@code http.port}, and the application writes it {@code vidocq.http.port}.
 *
 * <p>The key of the application is {@code vidocq.} followed by the key of Chappe, with one exception: the listeners.
 * Chappe's {@code listeners} and {@code listener.<name>.*} are {@code vidocq.chappe.listeners} and
 * {@code vidocq.chappe.listener.<name>.*}, the names they always had.</p>
 *
 * <table>
 *   <caption>Chappe's key, and the key of the application</caption>
 *   <tr><td>{@code http.*}, {@code https.*}, {@code tls.*}, {@code websocket.*}</td>
 *       <td>{@code vidocq.http.*}, {@code vidocq.https.*}, {@code vidocq.tls.*}, {@code vidocq.websocket.*}</td></tr>
 *   <tr><td>{@code listeners}</td><td>{@code vidocq.chappe.listeners}</td></tr>
 *   <tr><td>{@code listener.<name>.*}</td><td>{@code vidocq.chappe.listener.<name>.*}</td></tr>
 * </table>
 */
final class VidocqChappeSettings implements ChappeSettings {

    private static final String PREFIX = "vidocq.";
    /** Chappe's keys of the listeners start with this, and the application's with {@value #CHAPPE_PREFIX} first. */
    private static final String LISTENER = "listener";
    private static final String CHAPPE_PREFIX = "vidocq.chappe.";

    private final VidocqConfig config;

    private VidocqChappeSettings(VidocqConfig config) {
        this.config = config;
    }

    /** The settings {@code config} holds for Chappe. */
    static ChappeSettings of(VidocqConfig config) {
        return new VidocqChappeSettings(config);
    }

    /** The key of the application for a key of Chappe. */
    static String keyOf(String chappeKey) {
        return (chappeKey.startsWith(LISTENER) ? CHAPPE_PREFIX : PREFIX) + chappeKey;
    }

    @Override
    public Optional<String> value(String key) {
        return config.getValue(keyOf(key));
    }

    /**
     * The {@code vidocq.*} keys of the application, as Chappe names them. An environment variable lists itself under
     * its own name, {@code VIDOCQ_TLS_CERT}, and is not among them: Chappe asks for the keys it knows by name.
     */
    @Override
    public Set<String> keys() {
        Set<String> keys = new LinkedHashSet<>();
        for (String name : config.getPropertyNames()) {
            if (name == null || !name.startsWith(PREFIX)) {
                continue;
            }
            if (name.startsWith(CHAPPE_PREFIX + LISTENER)) {
                keys.add(name.substring(CHAPPE_PREFIX.length()));
            } else if (!name.startsWith(PREFIX + LISTENER)) {
                // vidocq.listener.* is no key of the application: it would read as vidocq.chappe.listener.*
                keys.add(name.substring(PREFIX.length()));
            }
        }
        return keys;
    }

    @Override
    public String name(String key) {
        return keyOf(key);
    }

    /**
     * {@code key}, or its {@code alias}, whichever the source of highest ordinal sets: the alias of the system
     * properties outranks the key of the application's {@code vidocq.properties}, as any other key would. Within one
     * source the key wins, being the more specific. A configuration that lists no source keeps the key first
     * (BUG-20261105-02).
     */
    @Override
    public String preferred(String key, String alias) {
        boolean aliasFirst = aliasSetHigher(keyOf(key), keyOf(alias));
        String first = aliasFirst ? alias : key;
        String second = aliasFirst ? key : alias;
        return value(first).isPresent() ? first : second;
    }

    /** Whether the source of highest ordinal that sets {@code key} or {@code alias} sets the alias and not the key. */
    private boolean aliasSetHigher(String key, String alias) {
        for (ConfigSource source : config.getConfigSources()) {
            if (source.getValue(key) != null) {
                return false;
            }
            if (source.getValue(alias) != null) {
                return true;
            }
        }
        return false;
    }
}
