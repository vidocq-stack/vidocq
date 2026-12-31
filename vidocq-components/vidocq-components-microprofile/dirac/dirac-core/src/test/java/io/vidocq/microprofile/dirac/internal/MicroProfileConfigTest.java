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

import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.Tag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code mp.metrics.*} keys are MicroProfile Config properties (MicroProfile Metrics 5.1, "Configuration for
 * Histogram and Timers" and "Tags"): they are read from every source of the configuration, {@code vidocq.properties}
 * included, which Vidocq adds as a {@link ConfigSource}.
 */
class MicroProfileConfigTest {
    private static final double[] DEFAULTS = {0.5};

    private final Thread thread = Thread.currentThread();
    private final ClassLoader previous = thread.getContextClassLoader();
    private final ClassLoader application = new URLClassLoader(new URL[0], previous);
    private Config config;

    @BeforeEach
    void configureTheApplication() {
        var resolver = ConfigProviderResolver.instance();
        config = resolver.getBuilder().withSources(new ApplicationSource(Map.of(
                "mp.metrics.distribution.percentiles", "orders=0.25",
                "mp.metrics.distribution.histogram.buckets", "orders=4,8",
                "mp.metrics.distribution.timer.buckets", "orders=10ms",
                "mp.metrics.tags", "tier=integration,method=none"))).build();
        resolver.registerConfig(config, application);
        thread.setContextClassLoader(application);
    }

    @AfterEach
    void releaseTheConfiguration() {
        thread.setContextClassLoader(previous);
        ConfigProviderResolver.instance().releaseConfig(config);
    }

    @Test
    void theDistributionKeysAreReadFromEverySource() {
        assertArrayEquals(new double[] {0.25}, DistributionConfig.resolvePercentiles("orders", DEFAULTS));
        assertArrayEquals(new double[] {4, 8}, DistributionConfig.resolveHistogramBuckets("orders"));
        assertArrayEquals(new double[] {10_000_000}, DistributionConfig.resolveTimerBuckets("orders"));
    }

    /**
     * MicroProfile Metrics 5.1, "Tags": "Global tags MUST NOT be added to the MetricID objects. Global tags must be
     * included in list of tags when metrics are exported."
     */
    @Test
    void theGlobalTagsAreExportedAndAreNotInTheMetricId() {
        var registry = new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE);
        registry.counter("hits").inc();
        registry.counter("requests", new Tag("method", "GET")).inc();

        var text = new OpenMetricsFormatter().format(registry);
        var json = new JsonMetricsFormatter().format(registry);

        assertTrue(text.contains("hits_total{method=\"none\",tier=\"integration\"} 1\n"), text);
        assertTrue(text.contains("requests_total{method=\"GET\",tier=\"integration\"} 1\n"), text);
        assertEquals("{\"hits;method=none;tier=integration\":1,\"requests;method=GET;tier=integration\":1}", json);
        assertEquals(Set.of(""), Set.copyOf(registry.getMetricIDs().stream()
                .map(id -> id.getTagsAsString().replace("method=\"GET\"", "")).toList()));
    }

    private record ApplicationSource(Map<String, String> values) implements ConfigSource {
        @Override
        public Set<String> getPropertyNames() {
            return values.keySet();
        }

        @Override
        public String getValue(String name) {
            return values.get(name);
        }

        @Override
        public String getName() {
            return "vidocq.properties";
        }
    }
}
