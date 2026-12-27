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
package io.vidocq.runtime.soak.driver;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** What a series tells beside its verdict: the medians of each hour, and the slope of the memory after the start. */
final class Trends {

    private static final long HOUR = 3_600;
    /** The slope is read from the fifth hour on, on the means of 10 minutes. */
    private static final long SLOPE_FROM = 4 * HOUR;
    private static final long BLOCK = 600;
    private static final int MIN_BLOCKS = 6;
    /** Half width of a 95 % confidence interval, in standard errors. */
    private static final double CONFIDENCE = 1.97;

    private Trends() {
    }

    static List<String> hourly(List<Sample> samples) {
        Map<Long, List<Sample>> hours = samples.stream()
                .collect(Collectors.groupingBy(s -> s.seconds() / HOUR, TreeMap::new, Collectors.toList()));
        return hours.entrySet().stream().map(e -> hour(e.getKey(), e.getValue())).toList();
    }

    static String hour(long hour, List<Sample> samples) {
        TreeSet<String> names = new TreeSet<>();
        samples.forEach(s -> names.addAll(s.values().keySet()));
        return names.stream()
                .map(name -> String.format(Locale.ROOT, "%s %.0f", name, median(samples, name)))
                .collect(Collectors.joining(", ", "hour " + hour + ": ", ""));
    }

    /** The median of the samples that carry {@code name}; 0 when none does. */
    static double median(List<Sample> samples, String name) {
        double[] sorted = samples.stream().filter(s -> s.has(name)).mapToDouble(s -> s.get(name)).sorted().toArray();
        return sorted.length == 0 ? 0 : sorted[sorted.length / 2];
    }

    /**
     * An indicator, which fails nothing: the upper bound of the confidence interval assumes independent points, which
     * a series with steps does not give.
     */
    static List<String> slopes(List<Sample> samples) {
        List<String> lines = new ArrayList<>();
        slope(samples, "rss_kb", 1_024.0, 1.5, lines);
        slope(samples, "live_heap", 1_024.0 * 1_024, 0.15, lines);
        return lines;
    }

    private static void slope(List<Sample> samples, String name, double perMib, double threshold, List<String> lines) {
        Map<Long, List<Sample>> blocks = samples.stream()
                .filter(s -> s.seconds() >= SLOPE_FROM && s.has(name))
                .collect(Collectors.groupingBy(s -> s.seconds() / BLOCK, TreeMap::new, Collectors.toList()));
        if (blocks.size() < MIN_BLOCKS) {
            return;
        }
        double[] x = blocks.values().stream()
                .mapToDouble(b -> b.stream().mapToLong(Sample::seconds).average().orElse(0) / HOUR).toArray();
        double[] y = blocks.values().stream()
                .mapToDouble(b -> b.stream().mapToDouble(s -> s.get(name)).average().orElse(0) / perMib).toArray();
        double meanX = mean(x);
        double meanY = mean(y);
        double up = 0;
        double down = 0;
        for (int i = 0; i < x.length; i++) {
            up += (x[i] - meanX) * (y[i] - meanY);
            down += (x[i] - meanX) * (x[i] - meanX);
        }
        if (down == 0) {
            return;
        }
        double slope = up / down;
        double residual = 0;
        for (int i = 0; i < x.length; i++) {
            double off = y[i] - meanY - slope * (x[i] - meanX);
            residual += off * off;
        }
        double upper = slope + CONFIDENCE * Math.sqrt(residual / (x.length - 2) / down);
        lines.add(String.format(Locale.ROOT, "slope from +4 h %s: %+.3f MiB/h, upper bound %.3f, %s %s (indicator only)",
                name, slope, upper, upper > threshold ? "ABOVE" : "under", threshold));
    }

    private static double mean(double[] values) {
        double sum = 0;
        for (double value : values) {
            sum += value;
        }
        return sum / values.length;
    }
}
