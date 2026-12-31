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

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests M3 — Histogram, spec MicroProfile Metrics 5.1.1 §3.3.
 */
class HistogramImplTest {
    private static final String HISTOGRAM_BUCKETS = "mp.metrics.distribution.histogram.buckets";

    @Test
    void tracksCountSumAndSnapshotStatistics() {
        var histogram = new HistogramImpl();
        histogram.update(10);
        histogram.update(20);
        histogram.update(30);
        histogram.update(40);

        assertEquals(4, histogram.getCount());
        assertEquals(100, histogram.getSum());
        assertEquals(40d, histogram.getSnapshot().getMax());
        assertEquals(25d, histogram.getSnapshot().getMean());
    }

    @Test
    void exposesExpectedPercentiles() {
        var histogram = new HistogramImpl();
        for (int value = 1; value <= 100; value++) {
            histogram.update(value);
        }

        var percentiles = histogram.getSnapshot().percentileValues();
        assertEquals(6, percentiles.length);
        assertEquals(50d, percentiles[0].getValue());
        assertEquals(75d, percentiles[1].getValue());
        assertEquals(95d, percentiles[2].getValue());
        assertEquals(98d, percentiles[3].getValue());
        assertEquals(99d, percentiles[4].getValue());
        assertEquals(100d, percentiles[5].getValue());
    }

    @Test
    void remainsCorrectUnder200VirtualThreads() throws Exception {
        var histogram = new HistogramImpl();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = java.util.stream.IntStream.range(0, 200)
                    .mapToObj(ignored -> executor.submit(() -> {
                        for (int i = 0; i < 1_000; i++) {
                            histogram.update(1);
                        }
                    }))
                    .toList();

            for (var future : futures) {
                future.get();
            }
        }

        assertEquals(200_000, histogram.getCount());
        assertEquals(200_000, histogram.getSum());
        assertEquals(1d, histogram.getSnapshot().getMax());
    }

    @Test
    void exposesTypedHistogramSnapshot() {
        var histogram = new HistogramImpl();
        histogram.update(3);
        histogram.update(7);
        histogram.update(10);

        var snapshot = histogram.snapshot();

        assertEquals(3, snapshot.count());
        assertEquals(20, snapshot.sum());
        assertEquals(3, snapshot.min());
        assertEquals(10, snapshot.max());
        assertEquals(7d, snapshot.p50());
        assertEquals(10d, snapshot.p75());
        assertEquals(10d, snapshot.p95());
    }

    /**
     * MicroProfile Metrics 5.1 §"Prometheus / OpenMetrics formats": the quantiles "should represent recent values".
     * Nothing asks for every value recorded: a histogram holds a bounded number of them, whatever its count.
     */
    @Test
    void holdsABoundedNumberOfValues() {
        var now = new AtomicLong();
        var histogram = new HistogramImpl(null, false, now::get);

        for (int minute = 0; minute < 60; minute++) {
            for (int i = 0; i < 2_000; i++) {
                histogram.update(i);
            }
            assertTrue(histogram.getSnapshot().size() <= RecentValues.MAX_VALUES,
                    () -> "values held: " + histogram.getSnapshot().size());
            now.addAndGet(RecentValues.SLICE_NANOS);
        }

        assertEquals(120_000, histogram.getCount());
    }

    @Test
    void countSumMaxAndBucketsStayExactWhenTheirValuesAreNoLongerHeld() {
        System.setProperty(HISTOGRAM_BUCKETS, "sizes=1000,10,10");
        try {
            var now = new AtomicLong();
            var histogram = new HistogramImpl("sizes", false, now::get);
            for (int i = 1; i <= 2_000; i++) {
                histogram.update(i);
            }
            now.addAndGet(RecentValues.SLICES * RecentValues.SLICE_NANOS);
            histogram.update(10);

            var snapshot = histogram.getSnapshot();
            assertEquals(1, snapshot.size());
            assertEquals(2_001, histogram.getCount());
            assertEquals(2_001_010, histogram.getSum());
            assertEquals(2_000d, snapshot.getMax());
            assertEquals(List.of("10.0:11", "1000.0:1001"), Arrays.stream(snapshot.bucketValues())
                    .map(bucket -> bucket.getBucket() + ":" + bucket.getCount()).toList());
            assertEquals(2_001, histogram.snapshot().count());
            assertEquals(2_000, histogram.snapshot().max());
            assertEquals(10d, histogram.snapshot().p50());
        } finally {
            System.clearProperty(HISTOGRAM_BUCKETS);
        }
    }
}
