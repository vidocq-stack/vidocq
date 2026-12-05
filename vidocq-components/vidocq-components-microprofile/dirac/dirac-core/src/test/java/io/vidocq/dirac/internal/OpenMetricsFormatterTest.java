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
package io.vidocq.dirac.internal;

import org.eclipse.microprofile.metrics.Metadata;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.MetricUnits;
import org.eclipse.microprofile.metrics.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests M6 - format OpenMetrics/Prometheus text.
 */
class OpenMetricsFormatterTest {
    private static final String TIMER_BUCKETS = "mp.metrics.distribution.timer.buckets";

    @Test
    void writesACountAboveTwoToThe53rdExactly() {
        var registry = new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE);
        // 2^53 + 1 has no double: written through a double, it became 9007199254740992.
        registry.counter("events").inc(9_007_199_254_740_993L);

        var output = new OpenMetricsFormatter().format(registry);

        assertTrue(output.contains("events_total 9007199254740993"), output);
    }

    @Test
    void formatsCounterGaugeHistogramAndTimer() {
        var registry = new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE);

        var counterMetadata = Metadata.builder()
                .withName("http.requests")
                .withDescription("Total HTTP requests")
                .withUnit(MetricUnits.NONE)
                .build();
        registry.counter(counterMetadata, new Tag("method", "GET")).inc(3);

        registry.gauge("memory.live", () -> 42L, new Tag("area", "heap"));

        var histogram = registry.histogram("payload.size", new Tag("channel", "http"));
        histogram.update(100);
        histogram.update(200);

        var timer = registry.timer("request.latency", new Tag("route", "/health"));
        timer.update(Duration.ofMillis(1));
        timer.update(Duration.ofMillis(2));

        var output = new OpenMetricsFormatter().format(registry);

        assertTrue(output.contains("# HELP http_requests Total HTTP requests"));
        assertTrue(output.contains("# TYPE http_requests counter"));
        assertTrue(output.contains("http_requests_total{method=\"GET\"} 3"));

        assertTrue(output.contains("# TYPE memory_live gauge"));
        assertTrue(output.contains("memory_live{area=\"heap\"} 42"));

        // MicroProfile Metrics 5.1, table 2: a histogram without buckets is a summary, with its quantiles.
        assertTrue(output.contains("# TYPE payload_size summary"), output);
        assertTrue(output.contains("payload_size{channel=\"http\",quantile=\"0.5\"} "), output);
        assertFalse(output.contains("payload_size_bucket"), output);
        assertTrue(output.contains("payload_size_count{channel=\"http\"} 2"));
        assertTrue(output.contains("payload_size_sum{channel=\"http\"} 300"));

        // The family of the samples: §"Timer" of the Prometheus format, "# TYPE myClass_myMethod_seconds summary".
        assertTrue(output.contains("# TYPE request_latency_seconds summary"), output);
        assertFalse(output.contains("request_latency_seconds_bucket"), output);
        assertTrue(output.contains("request_latency_seconds_count{route=\"/health\"} 2"));
        assertTrue(output.contains("request_latency_seconds_sum{route=\"/health\"} 0.003"));

        assertTrue(output.endsWith("# EOF\n"));
    }

    /**
     * MicroProfile Metrics 5.1 §"Defining histogram-buckets for histograms and timers": a timer with buckets switches
     * from {@code summary} to {@code histogram}, keeps its percentiles, has a {@code +Inf} bucket, and "the time units
     * defined by the property will be converted to second based buckets".
     */
    @Test
    void writesTheConfiguredBucketsOfATimerInSeconds() {
        System.setProperty(TIMER_BUCKETS, "alpha.timer=500ms,2s,3m");
        try {
            var registry = new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE);
            var timer = registry.timer("alpha.timer", new Tag("route", "/orders"));
            timer.update(Duration.ofMillis(700));
            timer.update(Duration.ofMillis(5_633));
            timer.update(Duration.ofMinutes(4));

            var output = new OpenMetricsFormatter().format(registry);

            assertTrue(output.contains("# TYPE alpha_timer_seconds histogram\n"), output);
            assertTrue(output.contains("alpha_timer_seconds{quantile=\"0.5\",route=\"/orders\"} 5.633\n"), output);
            assertTrue(output.contains("""
                    alpha_timer_seconds_bucket{le="0.5",route="/orders"} 0
                    alpha_timer_seconds_bucket{le="2",route="/orders"} 1
                    alpha_timer_seconds_bucket{le="180",route="/orders"} 2
                    alpha_timer_seconds_bucket{le="+Inf",route="/orders"} 3
                    alpha_timer_seconds_count{route="/orders"} 3
                    """), output);
        } finally {
            System.clearProperty(TIMER_BUCKETS);
        }
    }

    /** MicroProfile Metrics 5.1, table 2: {@code <name>_max}, a gauge, is {@code getSnapshot().getMax()} (BUG-20261205-91). */
    @Test
    void writesTheMaximumOfAHistogramAsAGauge() {
        var registry = new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE);
        var histogram = registry.histogram(Metadata.builder().withName("payload.size").withDescription("Payload size").build(),
                new Tag("channel", "http"));
        histogram.update(100);
        histogram.update(250);
        histogram.update(40);

        var output = new OpenMetricsFormatter().format(registry);

        assertTrue(output.contains("""
                # HELP payload_size_max Payload size
                # TYPE payload_size_max gauge
                payload_size_max{channel="http"} 250
                """), output);
    }

    /** The maximum of a timer is written in seconds, as its other samples (BUG-20261205-91). */
    @Test
    void writesTheMaximumOfATimerInSeconds() {
        var registry = new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE);
        var timer = registry.timer("request.latency", new Tag("route", "/health"));
        timer.update(Duration.ofMillis(2));
        timer.update(Duration.ofMillis(7));

        var output = new OpenMetricsFormatter().format(registry);

        assertTrue(output.contains("# TYPE request_latency_seconds_max gauge\n"), output);
        assertTrue(output.contains("request_latency_seconds_max{route=\"/health\"} 0.007\n"), output);
    }

    /** Each family has one HELP and one TYPE line, its samples together, whatever the number of tag sets. */
    @Test
    void writesOneMaximumFamilyForAHistogramWithTwoTagSets() {
        var registry = new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE);
        registry.histogram("payload.size", new Tag("channel", "http")).update(10);
        registry.histogram("payload.size", new Tag("channel", "grpc")).update(30);

        var output = new OpenMetricsFormatter().format(registry);

        assertTrue(output.contains("""
                # TYPE payload_size_max gauge
                payload_size_max{channel="grpc"} 30
                payload_size_max{channel="http"} 10
                """), output);
        assertEquals(output.indexOf("# TYPE payload_size summary"), output.lastIndexOf("# TYPE payload_size summary"), output);
    }

    /** A histogram with buckets is a Prometheus histogram, and keeps its quantiles (BUG-20261205-91). */
    @Test
    void writesTheConfiguredBucketsOfAHistogram() {
        System.setProperty("mp.metrics.distribution.histogram.buckets", "cookies=10,100");
        try {
            var registry = new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE);
            var histogram = registry.histogram("cookies");
            histogram.update(4);
            histogram.update(50);

            var output = new OpenMetricsFormatter().format(registry);

            assertTrue(output.contains("# TYPE cookies histogram\n"), output);
            assertTrue(output.contains("cookies{quantile=\"0.5\"} "), output);
            assertTrue(output.contains("""
                    cookies_bucket{le="10"} 1
                    cookies_bucket{le="100"} 2
                    cookies_bucket{le="+Inf"} 2
                    cookies_count 2
                    cookies_sum 54
                    """), output);
        } finally {
            System.clearProperty("mp.metrics.distribution.histogram.buckets");
        }
    }

    @Test
    void normalizesMetricAndLabelNames() {
        var registry = new MetricRegistryImpl(MetricRegistry.APPLICATION_SCOPE);
        registry.counter("9xx.errors", new Tag("status_code", "503")).inc();

        var output = new OpenMetricsFormatter().format(registry);

        assertTrue(output.contains("# TYPE _9xx_errors counter"));
        assertTrue(output.contains("_9xx_errors_total{status_code=\"503\"} 1"));
    }
}


