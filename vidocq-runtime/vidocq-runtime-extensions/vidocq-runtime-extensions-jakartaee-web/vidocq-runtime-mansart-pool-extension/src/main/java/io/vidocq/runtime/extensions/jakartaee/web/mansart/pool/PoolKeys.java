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
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The {@code vidocq.pool.*} keys no pool reads: a key is matched to the letter, capitals included, so a mistyped one
 * left its pool on the default without a word (BUG-20261204-54).
 */
final class PoolKeys {

    /** The keys of a pool, after {@code vidocq.pool.} or {@code vidocq.pool.<name>.}. */
    static final Set<String> SETTINGS = Set.of("url", "username", "password", "minIdle", "maxSize", "acquireTimeout",
            "idleTimeout", "maxLifetime", "validationTimeout", "validation", "validationQuery",
            "leakDetectionThreshold", "xa", "xaDataSourceClass");

    private static final String PREFIX = "vidocq.pool.";

    private PoolKeys() {
    }

    /**
     * One message per key of {@code keys} under {@code vidocq.pool.} that is no key of a pool. An environment variable
     * is listed under its own name and is none of them.
     */
    static List<String> ignored(Iterable<String> keys) {
        List<String> messages = new ArrayList<>();
        for (String key : keys) {
            if (key.startsWith(PREFIX)) {
                String[] segments = key.substring(PREFIX.length()).split("\\.", -1);
                String setting = segments[segments.length - 1];
                if (segments.length > 2 || !SETTINGS.contains(setting)) {
                    messages.add(key + " is ignored: no such setting of a pool. " + advice(key, segments.length, setting));
                }
            }
        }
        return messages;
    }

    private static String advice(String key, int segments, String setting) {
        Optional<String> meant = segments > 2 ? Optional.empty()
                : SETTINGS.stream().filter(known -> letters(known).equals(letters(setting))).findFirst();
        return meant.map(known -> "Did you mean " + key.substring(0, key.length() - setting.length()) + known + "?")
                .orElseGet(() -> "A pool has " + String.join(", ", new TreeSet<>(SETTINGS)) + ", after " + PREFIX
                        + " or " + PREFIX + "<name>.");
    }

    /** A setting without its capitals, hyphens and underscores: {@code max-size} is meant for {@code maxSize}. */
    private static String letters(String setting) {
        return setting.replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
    }
}
