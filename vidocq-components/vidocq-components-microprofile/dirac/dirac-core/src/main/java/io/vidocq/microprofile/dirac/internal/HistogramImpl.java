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

import io.vidocq.microprofile.dirac.api.HistogramSnapshot;
import org.eclipse.microprofile.metrics.Histogram;
import org.eclipse.microprofile.metrics.Snapshot;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * Histogram of bounded size: the count, the sum, the maximum and the configured buckets are exact since the histogram
 * was created, and the rest of a snapshot comes from a bounded sample of the recent values ({@link RecentValues}).
 */
final class HistogramImpl implements Histogram {
    private static final double[] DEFAULT_PERCENTILES = {0.5d, 0.75d, 0.95d, 0.98d, 0.99d, 0.999d};

    private final LongAdder count = new LongAdder();
    private final LongAdder sum = new LongAdder();
    private final LongAccumulator max = new LongAccumulator(Long::max, Long.MIN_VALUE);
    private final RecentValues recentValues;
    private final double[] configuredPercentiles;
    /** The upper bounds, in ascending order, each of them once. */
    private final double[] configuredBuckets;
    /** The number of values between each bound and the one before it: one increment per value recorded. */
    private final LongAdder[] bucketCounts;

    HistogramImpl() {
        this(null, false);
    }

    HistogramImpl(String metricName, boolean timerMetric) {
        this(metricName, timerMetric, System::nanoTime);
    }

    HistogramImpl(String metricName, boolean timerMetric, LongSupplier clock) {
        this.recentValues = new RecentValues(clock);
        this.configuredPercentiles = DistributionConfig.resolvePercentiles(metricName, DEFAULT_PERCENTILES);
        var buckets = timerMetric
                ? DistributionConfig.resolveTimerBuckets(metricName)
                : DistributionConfig.resolveHistogramBuckets(metricName);
        this.configuredBuckets = Arrays.stream(buckets).sorted().distinct().toArray();
        this.bucketCounts = new LongAdder[configuredBuckets.length];
        Arrays.setAll(bucketCounts, _ -> new LongAdder());
    }

    @Override
    public void update(int value) {
        update((long) value);
    }

    @Override
    public void update(long value) {
        // The count before the buckets: a reader takes them in the other order, so no bucket exceeds the count.
        count.increment();
        sum.add(value);
        max.accumulate(value);
        countInBucket(value);
        recentValues.add(value);
    }

    private void countInBucket(long value) {
        if (bucketCounts.length == 0) {
            return;
        }
        double bound = value;
        var found = Arrays.binarySearch(configuredBuckets, bound);
        var bucket = found >= 0 ? found : -found - 1;
        if (bucket < bucketCounts.length) {
            bucketCounts[bucket].increment();
        }
    }

    @Override
    public long getCount() {
        return count.sum();
    }

    @Override
    public long getSum() {
        return sum.sum();
    }

    @Override
    public Snapshot getSnapshot() {
        return new HistogramSnapshotImpl(recentValues.sample(), highest(), configuredPercentiles, buckets());
    }

    /** The highest value recorded, 0 when there is none. */
    private long highest() {
        var highest = max.get();
        return highest == Long.MIN_VALUE ? 0L : highest;
    }

    private Snapshot.HistogramBucket[] buckets() {
        var result = new Snapshot.HistogramBucket[configuredBuckets.length];
        long atOrBelow = 0L;
        for (int index = 0; index < result.length; index++) {
            atOrBelow += bucketCounts[index].sum();
            result[index] = new Snapshot.HistogramBucket(configuredBuckets[index], atOrBelow);
        }
        return result;
    }

    HistogramSnapshot snapshot() {
        var snapshot = (HistogramSnapshotImpl) getSnapshot();
        var percentileValues = snapshot.percentileValues();
        double p50 = percentileValueAt(percentileValues, 0);
        double p75 = percentileValueAt(percentileValues, 1);
        double p95 = percentileValueAt(percentileValues, 2);
        double p98 = percentileValueAt(percentileValues, 3);
        double p99 = percentileValueAt(percentileValues, 4);
        double p999 = percentileValueAt(percentileValues, 5);
        return new HistogramSnapshot(
                getCount(),
                getSum(),
                snapshot.sample.min(),
                snapshot.highest,
                snapshot.getMean(),
                p50,
                p75,
                p95,
                p98,
                p99,
                p999
        );
    }

    private static double percentileValueAt(Snapshot.PercentileValue[] values, int index) {
        if (index < 0 || index >= values.length) {
            return 0d;
        }
        return values[index].getValue();
    }

    private static final class HistogramSnapshotImpl extends Snapshot {
        private final RecentValues.Sample sample;
        private final long highest;
        private final double[] percentiles;
        private final HistogramBucket[] buckets;

        private HistogramSnapshotImpl(RecentValues.Sample sample, long highest, double[] percentiles,
                                      HistogramBucket[] buckets) {
            this.sample = sample;
            this.highest = highest;
            this.percentiles = percentiles;
            this.buckets = buckets;
        }

        /** "The number of values in the snapshot": those of the sample, not the count of the histogram. */
        @Override
        public long size() {
            return sample.size();
        }

        @Override
        public double getMax() {
            return highest;
        }

        @Override
        public double getMean() {
            return sample.mean();
        }

        @Override
        public PercentileValue[] percentileValues() {
            var result = new PercentileValue[percentiles.length];
            for (int index = 0; index < percentiles.length; index++) {
                var percentile = percentiles[index];
                result[index] = new PercentileValue(percentile, sample.quantile(percentile));
            }
            return result;
        }

        @Override
        public HistogramBucket[] bucketValues() {
            return buckets.clone();
        }

        @Override
        public void dump(OutputStream output) {
            var builder = new StringBuilder();
            for (var value : sample.values()) {
                builder.append(value).append('\n');
            }
            try {
                output.write(builder.toString().getBytes(StandardCharsets.UTF_8));
            } catch (IOException exception) {
                throw new IllegalStateException("Unable to dump histogram snapshot", exception);
            }
        }
    }
}
