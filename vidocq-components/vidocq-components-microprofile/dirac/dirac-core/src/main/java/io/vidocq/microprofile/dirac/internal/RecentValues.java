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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongSupplier;

/**
 * A bounded sample of the values recorded in the last five to six minutes: what the quantiles, the mean and the dump
 * of a histogram or a timer are computed from.
 *
 * <p>MicroProfile Metrics 5.1, "Prometheus / OpenMetrics formats": the quantile values "should represent recent
 * values (typically from the last 5-10 minutes)". The window is the current minute and the five before it, each in its
 * slice. A slice holds at most {@value #SLICE_CAPACITY} values: the first ones, then a uniform random sample of the
 * slice (reservoir sampling, Vitter's algorithm R). A slice that leaves the window is replaced when its place is
 * needed, so the memory is at most {@value #MAX_VALUES} values, whatever the number of calls and the uptime.</p>
 *
 * <p>Why slices and not the last N values: under load, the last N values are those of the last milliseconds before
 * the scrape. Why not an exponentially decaying reservoir: it keeps its values ordered by priority and rescales them
 * from time to time, which needs a lock around the whole sample.</p>
 *
 * <p>Recording takes no lock: one atomic increment, and one write while the slice is not full, less and less often
 * after that. A slice of which only a sample is held weighs what it recorded: a busy minute counts for its calls, not
 * for the values that are left of them.</p>
 */
final class RecentValues {
    static final int SLICES = 6;
    static final int SLICE_CAPACITY = 512;
    /** A slice is allocated by chunks: a metric recorded a few times a minute, the common case, holds one of them. */
    private static final int CHUNK_CAPACITY = 32;
    /** The bound: no more values than this are ever held. */
    static final int MAX_VALUES = SLICES * SLICE_CAPACITY;
    static final long SLICE_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final LongSupplier clock;
    private final long start;
    private final AtomicReferenceArray<Slice> window = new AtomicReferenceArray<>(SLICES);

    /**
     * @param clock a monotonic clock in nanoseconds, {@link System#nanoTime()} outside tests
     */
    RecentValues(LongSupplier clock) {
        this.clock = clock;
        this.start = clock.getAsLong();
    }

    void add(long value) {
        sliceAt(minute()).add(value);
    }

    /** The values held for the window that ends now, sorted. */
    Sample sample() {
        long oldest = minute() - SLICES + 1;
        var held = new ArrayList<WeightedValue>();
        for (int index = 0; index < SLICES; index++) {
            var slice = window.get(index);
            if (slice != null && slice.minute >= oldest) {
                slice.copyTo(held);
            }
        }
        held.sort(Comparator.comparingLong(WeightedValue::value));
        return new Sample(held);
    }

    private long minute() {
        return (clock.getAsLong() - start) / SLICE_NANOS;
    }

    private Slice sliceAt(long minute) {
        var index = (int) (minute % SLICES);
        var current = window.get(index);
        if (current != null && current.minute >= minute) {
            return current;
        }
        var fresh = new Slice(minute);
        var witness = window.compareAndExchange(index, current, fresh);
        return witness == current ? fresh : witness;
    }

    /** One minute of values. */
    private static final class Slice {
        /** A place claimed and not written yet. No duration is that low, and a histogram value is moved off it. */
        private static final long UNSET = Long.MIN_VALUE;
        private static final long[] ALL_UNSET = new long[CHUNK_CAPACITY];

        static {
            Arrays.fill(ALL_UNSET, UNSET);
        }

        private final long minute;
        private final AtomicLong recorded = new AtomicLong();
        private final AtomicReferenceArray<AtomicLongArray> chunks =
                new AtomicReferenceArray<>(SLICE_CAPACITY / CHUNK_CAPACITY);

        private Slice(long minute) {
            this.minute = minute;
        }

        private void add(long value) {
            long rank = recorded.getAndIncrement();
            long place = rank < SLICE_CAPACITY ? rank : ThreadLocalRandom.current().nextLong(rank + 1);
            if (place < SLICE_CAPACITY) {
                chunkAt((int) place / CHUNK_CAPACITY).set((int) place % CHUNK_CAPACITY, Math.max(value, UNSET + 1));
            }
        }

        private AtomicLongArray chunkAt(int index) {
            var chunk = chunks.get(index);
            if (chunk != null) {
                return chunk;
            }
            var fresh = new AtomicLongArray(ALL_UNSET);
            var witness = chunks.compareAndExchange(index, null, fresh);
            return witness == null ? fresh : witness;
        }

        private void copyTo(List<WeightedValue> held) {
            long total = recorded.get();
            double weight = Math.max(1d, (double) total / SLICE_CAPACITY);
            for (int index = 0; index < chunks.length(); index++) {
                var chunk = chunks.get(index);
                for (int place = 0; chunk != null && place < CHUNK_CAPACITY; place++) {
                    long value = chunk.get(place);
                    if (value != UNSET) {
                        held.add(new WeightedValue(value, weight));
                    }
                }
            }
        }
    }

    /** A value held, and the number of recorded values it stands for. */
    private record WeightedValue(long value, double weight) {
    }

    /** The values of the window, sorted, at the moment {@link RecentValues#sample()} was called. */
    static final class Sample {
        private final List<WeightedValue> sorted;
        private final double totalWeight;

        private Sample(List<WeightedValue> sorted) {
            this.sorted = sorted;
            this.totalWeight = sorted.stream().mapToDouble(WeightedValue::weight).sum();
        }

        int size() {
            return sorted.size();
        }

        long[] values() {
            return sorted.stream().mapToLong(WeightedValue::value).toArray();
        }

        /** The lowest value held, 0 when the window is empty. */
        long min() {
            return sorted.isEmpty() ? 0L : sorted.getFirst().value();
        }

        /** The mean of the window, 0 when it is empty. */
        double mean() {
            if (sorted.isEmpty()) {
                return 0d;
            }
            return sorted.stream().mapToDouble(held -> held.value() * held.weight()).sum() / totalWeight;
        }

        /**
         * The lowest value held with at least this part of the window at or below it.
         *
         * @return the value, {@code NaN} when the window is empty: MicroProfile Metrics 5.1, "If no data is available
         *         from that timeframe, the value must be set to NaN"
         */
        double quantile(double quantile) {
            if (sorted.isEmpty()) {
                return Double.NaN;
            }
            double rank = quantile * totalWeight;
            double atOrBelow = 0d;
            for (var held : sorted) {
                atOrBelow += held.weight();
                if (atOrBelow >= rank) {
                    return held.value();
                }
            }
            return sorted.getLast().value();
        }
    }
}
