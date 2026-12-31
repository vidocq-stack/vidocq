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

import org.eclipse.microprofile.metrics.Counter;
import org.eclipse.microprofile.metrics.Gauge;
import org.eclipse.microprofile.metrics.Histogram;
import org.eclipse.microprofile.metrics.Metadata;
import org.eclipse.microprofile.metrics.Metric;
import org.eclipse.microprofile.metrics.MetricID;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.MetricUnits;
import org.eclipse.microprofile.metrics.Snapshot;
import org.eclipse.microprofile.metrics.Timer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Formatte un registre en exposition texte OpenMetrics/Prometheus.
 */
public final class OpenMetricsFormatter {
    private static final String BUCKET_SUFFIX = "_bucket";
    private static final String TOTAL_SUFFIX = "_total";

    public String format(MetricRegistry registry) {
        return format(
                Objects.requireNonNull(registry, "registry must not be null").getMetrics(),
                registry);
    }

    public String format(Map<MetricID, Metric> metrics, MetricRegistry metadataSource) {
        Objects.requireNonNull(metrics, "metrics must not be null");
        Objects.requireNonNull(metadataSource, "metadataSource must not be null");
        var globalTags = GlobalTags.configured();
        var builder = new StringBuilder();
        // One HELP and one TYPE line per family, its samples together: the metrics are grouped by name.
        var byName = new LinkedHashMap<String, List<Map.Entry<MetricID, Metric>>>();
        for (Map.Entry<MetricID, Metric> entry : metrics.entrySet()) {
            byName.computeIfAbsent(entry.getKey().getName(), name -> new ArrayList<>()).add(entry);
        }

        for (var family : byName.entrySet()) {
            var normalizedName = normalizeName(family.getKey());
            var metadata = metadataSource.getMetadata(family.getKey());
            var entries = family.getValue();

            var first = entries.getFirst().getValue();
            var familyName = familyName(normalizedName, first, metadata);
            var description = description(metadata, normalizedName);

            appendHeader(builder, familyName, description, prometheusType(first));
            for (var entry : entries) {
                appendMetricValue(builder, familyName, globalTags.exportedWith(entry.getKey()), entry.getValue());
            }
            appendMaximumFamily(builder, familyName, description, entries, globalTags);
        }

        builder.append("# EOF\n");
        return builder.toString();
    }

    /**
     * MicroProfile Metrics 5.1.1, Prometheus format: the unit of the metadata ends the name of a gauge, a counter
     * ({@code messages_processed_events_total}) and a histogram ({@code distance_to_hole_meters}), as given, without
     * conversion; a timer is in seconds. {@code none} adds nothing, and a name that already ends with its unit does not
     * get it twice.
     */
    private static String familyName(String normalizedName, Metric metric, Metadata metadata) {
        if (metric instanceof Timer) {
            return withSuffix(normalizedName, "seconds");
        }
        var unit = metadata == null ? null : metadata.getUnit();
        var hasUnit = unit != null && !unit.isBlank() && !MetricUnits.NONE.equals(unit);
        if (metric instanceof Counter) {
            var base = normalizedName.endsWith(TOTAL_SUFFIX)
                    ? normalizedName.substring(0, normalizedName.length() - TOTAL_SUFFIX.length())
                    : normalizedName;
            return (hasUnit ? withSuffix(base, normalizeName(unit)) : base) + TOTAL_SUFFIX;
        }
        return hasUnit ? withSuffix(normalizedName, normalizeName(unit)) : normalizedName;
    }

    private static String withSuffix(String name, String suffix) {
        return name.endsWith("_" + suffix) ? name : name + "_" + suffix;
    }

    private static void appendHeader(StringBuilder builder, String family, String description, String type) {
        builder.append("# HELP ").append(family).append(' ').append(escapeHelp(description)).append('\n');
        builder.append("# TYPE ").append(family).append(' ').append(type).append('\n');
    }

    private static String description(Metadata metadata, String normalizedName) {
        return metadata != null && metadata.getDescription() != null && !metadata.getDescription().isBlank()
                ? metadata.getDescription()
                : normalizedName;
    }

    /**
     * MicroProfile Metrics 5.1, table 2: a histogram or a timer also has a {@code <name>_max} gauge, the value of
     * {@code getSnapshot().getMax()}; a timer's in seconds (BUG-20261205-91).
     */
    private static void appendMaximumFamily(StringBuilder builder, String familyName, String description,
                                            List<Map.Entry<MetricID, Metric>> entries, GlobalTags globalTags) {
        var first = entries.getFirst().getValue();
        if (!(first instanceof Histogram) && !(first instanceof Timer)) {
            return;
        }
        var family = familyName + "_max";
        appendHeader(builder, family, description, "gauge");
        for (var entry : entries) {
            var tags = globalTags.exportedWith(entry.getKey());
            if (entry.getValue() instanceof Timer timer) {
                appendSample(builder, family, tags, Map.of(), nanosToSeconds(timer.getSnapshot().getMax()));
            } else if (entry.getValue() instanceof Histogram histogram) {
                appendSample(builder, family, tags, Map.of(), histogram.getSnapshot().getMax());
            }
        }
    }

    private static void appendMetricValue(StringBuilder builder, String familyName, SortedMap<String, String> tags, Metric metric) {
        if (metric instanceof Counter counter) {
            appendSample(builder, familyName, tags, Map.of(), counter.getCount());
            return;
        }

        if (metric instanceof Gauge<?> gauge) {
            appendSample(builder, familyName, tags, Map.of(), toDouble(gauge.getValue()));
            return;
        }

        if (metric instanceof Histogram histogram) {
            appendHistogram(builder, familyName, tags, histogram);
            return;
        }

        if (metric instanceof Timer timer) {
            appendTimer(builder, familyName, tags, timer);
        }
    }

    private static void appendHistogram(StringBuilder builder, String familyName, SortedMap<String, String> tags, Histogram histogram) {
        var snapshot = histogram.getSnapshot();
        // MicroProfile Metrics 5.1, table 2: the quantiles, then the buckets when some are configured.
        for (Snapshot.PercentileValue percentile : snapshot.percentileValues()) {
            appendSample(builder, familyName, tags,
                    Map.of("quantile", formatNumber(percentile.getPercentile())), percentile.getValue());
        }
        var buckets = snapshot.bucketValues();
        for (Snapshot.HistogramBucket bucket : buckets) {
            appendSample(builder, familyName + BUCKET_SUFFIX, tags,
                    Map.of("le", formatNumber(bucket.getBucket())), bucket.getCount());
        }
        if (buckets.length > 0) {
            appendSample(builder, familyName + BUCKET_SUFFIX, tags, Map.of("le", "+Inf"), histogram.getCount());
        }
        appendSample(builder, familyName + "_count", tags, Map.of(), histogram.getCount());
        appendSample(builder, familyName + "_sum", tags, Map.of(), histogram.getSum());
    }

    private static void appendTimer(StringBuilder builder, String secondsName, SortedMap<String, String> tags, Timer timer) {
        var snapshot = timer.getSnapshot();
        for (Snapshot.PercentileValue percentile : snapshot.percentileValues()) {
            appendSample(builder, secondsName, tags,
                    Map.of("quantile", formatNumber(percentile.getPercentile())), nanosToSeconds(percentile.getValue()));
        }
        var buckets = snapshot.bucketValues();
        for (Snapshot.HistogramBucket bucket : buckets) {
            appendSample(builder, secondsName + BUCKET_SUFFIX, tags,
                    Map.of("le", formatNumber(nanosToSeconds(bucket.getBucket()))), bucket.getCount());
        }
        if (buckets.length > 0) {
            appendSample(builder, secondsName + BUCKET_SUFFIX, tags, Map.of("le", "+Inf"), timer.getCount());
        }
        appendSample(builder, secondsName + "_count", tags, Map.of(), timer.getCount());
        appendSample(builder, secondsName + "_sum", tags, Map.of(), nanosToSeconds(timer.getElapsedTime().toNanos()));
    }

    /** A count or a sum of longs is written as the long itself: a double would round it above 2^53. */
    private static void appendSample(StringBuilder builder,
                                     String sampleName,
                                     SortedMap<String, String> tags,
                                     Map<String, String> extraLabels,
                                     long value) {
        builder.append(sampleName).append(renderLabels(tags, extraLabels)).append(' ').append(value).append('\n');
    }

    private static void appendSample(StringBuilder builder,
                                     String sampleName,
                                     SortedMap<String, String> tags,
                                     Map<String, String> extraLabels,
                                     double value) {
        builder.append(sampleName).append(renderLabels(tags, extraLabels)).append(' ').append(formatNumber(value)).append('\n');
    }

    private static String renderLabels(SortedMap<String, String> tags, Map<String, String> extraLabels) {
        var labels = new TreeMap<>(tags);
        labels.putAll(extraLabels);

        if (labels.isEmpty()) {
            return "";
        }

        var builder = new StringBuilder("{");
        var first = true;
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            builder.append(normalizeName(entry.getKey()))
                    .append("=\"")
                    .append(escapeLabel(entry.getValue()))
                    .append('"');
        }
        return builder.append('}').toString();
    }

    private static String normalizeName(String input) {
        var source = Objects.requireNonNull(input, "input must not be null");
        var builder = new StringBuilder(source.length());
        for (int i = 0; i < source.length(); i++) {
            var c = source.charAt(i);
            if (Character.isAlphabetic(c) || Character.isDigit(c) || c == '_' || c == ':') {
                builder.append(c);
            } else {
                builder.append('_');
            }
        }
        if (builder.isEmpty()) {
            return "metric";
        }
        var first = builder.charAt(0);
        if (!(Character.isAlphabetic(first) || first == '_' || first == ':')) {
            builder.insert(0, '_');
        }
        return builder.toString();
    }

    private static String prometheusType(Metric metric) {
        if (metric instanceof Counter) {
            return "counter";
        }
        if (metric instanceof Gauge) {
            return "gauge";
        }
        if (metric instanceof Histogram histogram) {
            // MicroProfile Metrics 5.1, table 2 and "Defining histogram-buckets for histograms and timers".
            return histogram.getSnapshot().bucketValues().length > 0 ? "histogram" : "summary";
        }
        if (metric instanceof Timer timer) {
            // MicroProfile Metrics 5.1, "Defining histogram-buckets for histograms and timers".
            return timer.getSnapshot().bucketValues().length > 0 ? "histogram" : "summary";
        }
        return "untyped";
    }

    /** The name of the samples of a timer, and of its HELP and TYPE lines: a timer is written in seconds. */
    private static String formatNumber(double value) {
        if (Double.isNaN(value)) {
            return "NaN";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "+Inf" : "-Inf";
        }
        if (Math.rint(value) == value) {
            return Long.toString((long) value);
        }
        return Double.toString(value);
    }

    private static double toDouble(Object value) {
        if (value == null) {
            return Double.NaN;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        throw new IllegalArgumentException("Gauge value must be a Number but was " + value.getClass().getName());
    }

    private static double nanosToSeconds(long nanos) {
        return nanos / 1_000_000_000d;
    }

    private static double nanosToSeconds(double nanos) {
        return nanos / 1_000_000_000d;
    }

    private static String escapeHelp(String value) {
        return value.replace("\\", "\\\\").replace("\n", "\\n");
    }

    private static String escapeLabel(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}


