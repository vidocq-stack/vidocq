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

import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bounded sample of recent values, MicroProfile Metrics 5.1 §"Prometheus / OpenMetrics formats": "Quantile values
 * [...] should represent recent values (typically from the last 5-10 minutes). If no data is available from that
 * timeframe, the value must be set to NaN."
 */
class RecentValuesTest {

    private final AtomicLong now = new AtomicLong(42);
    private final RecentValues recent = new RecentValues(now::get);

    @Test
    void holdsEveryValueOfAQuietMinute() {
        recent.add(3);
        recent.add(1);
        recent.add(2);

        var sample = recent.sample();

        assertArrayEquals(new long[] {1, 2, 3}, sample.values());
        assertEquals(1, sample.min());
        assertEquals(2d, sample.mean());
        assertEquals(2d, sample.quantile(0.5));
        assertEquals(3d, sample.quantile(1d));
    }

    @Test
    void holdsAFullSliceAtMostForABusyMinute() {
        add(10_000, 7);

        assertEquals(RecentValues.SLICE_CAPACITY, recent.sample().size());
    }

    @Test
    void aValueLeavesTheWindowAfterSixMinutes() {
        recent.add(5);

        now.addAndGet((RecentValues.SLICES - 1) * RecentValues.SLICE_NANOS);
        assertEquals(5d, recent.sample().quantile(0.5));

        now.addAndGet(RecentValues.SLICE_NANOS);
        var empty = recent.sample();
        assertEquals(0, empty.size());
        assertEquals(Double.NaN, empty.quantile(0.5));
        assertEquals(0d, empty.mean());
        assertEquals(0, empty.min());
    }

    /** 10 000 calls at 1 and 300 at 1 000: 512 and 300 values are held, and the median is still 1. */
    @Test
    void aBusyMinuteCountsForItsCallsNotForTheValuesHeld() {
        add(10_000, 1);
        now.addAndGet(RecentValues.SLICE_NANOS);
        add(300, 1_000);

        var sample = recent.sample();

        assertEquals(1d, sample.quantile(0.95));
        assertEquals(1_000d, sample.quantile(0.98));
        assertEquals((10_000d + 300_000d) / 10_300d, sample.mean(), 0.000_1);
    }

    @Test
    void theLowestLongIsHeldAsItsNeighbour() {
        recent.add(Long.MIN_VALUE);

        assertArrayEquals(new long[] {Long.MIN_VALUE + 1}, recent.sample().values());
    }

    @Test
    void staysBoundedWhenVirtualThreadsRecordAcrossTheMinutes() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = IntStream.range(0, 200).mapToObj(_ -> executor.submit(() -> {
                for (int i = 0; i < 1_000; i++) {
                    recent.add(1);
                    now.addAndGet(RecentValues.SLICE_NANOS / 1_000);
                }
            })).toList();
            for (var task : tasks) {
                task.get();
            }
        }

        var sample = recent.sample();
        assertTrue(sample.size() > 0 && sample.size() <= RecentValues.MAX_VALUES, () -> "held: " + sample.size());
        assertEquals(1d, sample.quantile(0.5));
    }

    private void add(int times, long value) {
        for (int i = 0; i < times; i++) {
            recent.add(value);
        }
    }
}
