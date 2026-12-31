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
package io.vidocq.microprofile.dirac.internal;

import org.eclipse.microprofile.metrics.MetricID;

import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The global tags, {@code mp.metrics.tags=app=shop,tier=integration}. MicroProfile Metrics 5.1, "Tags": they "MUST NOT
 * be added to the MetricID objects" and "must be included in list of tags when metrics are exported".
 *
 * <p>{@code mp.metrics.appName}, the {@code mp_app} tag of a server with several applications, is not read: the
 * specification makes it optional, and needless for a single application ("Usage of MicroProfile Metrics in application
 * servers with multiple applications").</p>
 */
public final class GlobalTags {
    private static final String KEY = "mp.metrics.tags";
    private static final Pattern NAME = Pattern.compile("[a-zA-Z_]\\w*");
    private static final Pattern COMMA = Pattern.compile("(?<!\\\\),");
    private static final Pattern EQUALS = Pattern.compile("(?<!\\\\)=");

    private final SortedMap<String, String> tags;

    private GlobalTags(SortedMap<String, String> tags) {
        this.tags = tags;
    }

    /**
     * Reads the global tags, to find what is wrong with them when the application starts and not at the first scrape.
     *
     * @throws IllegalArgumentException if a tag has no value, or an illegal or reserved name
     */
    public static void check() {
        configured();
    }

    /** The tags a metric is exported with: the global ones, and its own, which win. */
    SortedMap<String, String> exportedWith(MetricID metricId) {
        var exported = new TreeMap<>(tags);
        for (var tag : metricId.getTagsAsArray()) {
            exported.put(tag.getTagName(), tag.getTagValue());
        }
        return exported;
    }

    /**
     * The global tags of the configuration.
     *
     * @throws IllegalArgumentException if a tag has no value, or an illegal or reserved name
     */
    static GlobalTags configured() {
        var value = MetricsConfig.value(KEY);
        return new GlobalTags(value == null || value.isBlank() ? new TreeMap<>() : parse(value.strip()));
    }

    private static SortedMap<String, String> parse(String value) {
        var tags = new TreeMap<String, String>();
        for (var tag : COMMA.split(value, -1)) {
            var parts = EQUALS.split(tag, 2);
            var name = parts[0].strip();
            if (parts.length != 2 || !NAME.matcher(name).matches()) {
                throw new IllegalArgumentException(KEY + ": '" + tag + "' is not a tag. Expected name=value, with a name"
                        + " of ASCII letters, digits and underscores, and a backslash before a '=' or a ',' of the value");
            }
            if (MetricRegistryImpl.isReservedTag(name)) {
                throw new IllegalArgumentException(KEY + ": the tag name '" + name + "' is reserved");
            }
            tags.put(name, parts[1].replace("\\=", "=").replace("\\,", ","));
        }
        return tags;
    }
}
