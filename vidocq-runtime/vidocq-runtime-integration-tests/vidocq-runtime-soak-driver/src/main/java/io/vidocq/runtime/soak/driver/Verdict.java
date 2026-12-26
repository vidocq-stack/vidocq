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

/**
 * Judges a soak series: no error, no stall, and no measure that keeps growing once the warm-up is over. Growth is the
 * median of the last third of the run against the median of its first third, with a margin per measure, so that one
 * spike decides nothing.
 */
public record Verdict(Outcome outcome, List<String> failures, List<String> measures) {

    public enum Outcome { PASSED, FAILED, INCONCLUSIVE }

    /** Fewer samples than this after the warm-up (10 minutes at one every 10 s) cannot show a trend. */
    private static final int MIN_SAMPLES = 60;

    private static final int MIN_POINTS = 6;

    /** A measure and the margin its growth may take: a share of its start, plus a fixed amount. */
    private record Bound(String name, double share, double fixed) {
    }

    private static final List<Bound> BOUNDS = List.of(
            new Bound("live_heap", 0.10, 8 * 1024 * 1024),
            new Bound("rss_kb", 0.10, 48 * 1024),
            new Bound("threads", 0.10, 8),
            new Bound("fds", 0.10, 16),
            new Bound("sockets", 0.10, 16),
            new Bound("classes", 0.02, 200),
            new Bound("direct_bytes", 0.10, 8 * 1024 * 1024),
            // Latency: twice the start, plus 5 ms
            new Bound("p99_us", 1.0, 5_000));

    public static Verdict of(List<Sample> samples, long warmUpSeconds) {
        List<String> failures = new ArrayList<>();
        List<String> measures = new ArrayList<>();
        List<Sample> loaded = samples.stream().filter(s -> !s.has("drained")).toList();

        count(loaded, "errors", failures);
        count(loaded, "sample_failed", failures);
        long stalls = loaded.stream().filter(s -> s.has("requests") && s.get("requests") == 0).count();
        if (stalls > 0) {
            failures.add("requests: " + stalls + " windows of 10 s without any request answered");
        }
        samples.stream().filter(s -> s.has("drained")).forEach(s -> {
            if (s.get("pool_active") > 0 || s.get("pool_waiting") > 0) {
                failures.add("pool_active: " + (int) s.get("pool_active") + " connections borrowed, "
                        + (int) s.get("pool_waiting") + " borrowers waiting once the load stopped");
            }
        });

        List<Sample> judged = loaded.stream().filter(s -> s.seconds() >= warmUpSeconds).toList();
        for (Bound bound : BOUNDS) {
            growth(judged, bound, failures, measures);
        }

        Outcome outcome;
        if (!failures.isEmpty()) {
            outcome = Outcome.FAILED;
        } else if (judged.size() < MIN_SAMPLES) {
            outcome = Outcome.INCONCLUSIVE;
        } else {
            outcome = Outcome.PASSED;
        }
        return new Verdict(outcome, List.copyOf(failures), List.copyOf(measures));
    }

    private static void count(List<Sample> samples, String name, List<String> failures) {
        double total = samples.stream().mapToDouble(s -> s.get(name)).sum();
        if (total > 0) {
            String what = name.equals("sample_failed") ? "sample: " : name + ": ";
            failures.add(what + (long) total + " " + name);
        }
    }

    private static void growth(List<Sample> samples, Bound bound, List<String> failures, List<String> measures) {
        List<Sample> points = samples.stream().filter(s -> s.has(bound.name())).toList();
        if (points.size() < MIN_POINTS) {
            measures.add(bound.name() + ": " + points.size() + " points, not judged");
            return;
        }
        int third = points.size() / 3;
        double start = median(points.subList(0, third), bound.name());
        double end = median(points.subList(points.size() - third, points.size()), bound.name());
        String line = String.format(Locale.ROOT, "%s: first third %.0f, last third %.0f, slope %.0f per hour",
                bound.name(), start, end, slopePerHour(points, bound.name()));
        measures.add(line);
        if (end > start * (1 + bound.share()) + bound.fixed()) {
            failures.add(line);
        }
    }

    private static double median(List<Sample> points, String name) {
        double[] sorted = points.stream().mapToDouble(s -> s.get(name)).sorted().toArray();
        return sorted[sorted.length / 2];
    }

    /** Least squares slope of the measure over time. */
    private static double slopePerHour(List<Sample> points, String name) {
        double meanX = points.stream().mapToDouble(Sample::seconds).average().orElse(0);
        double meanY = points.stream().mapToDouble(s -> s.get(name)).average().orElse(0);
        double up = 0;
        double down = 0;
        for (Sample point : points) {
            double dx = point.seconds() - meanX;
            up += dx * (point.get(name) - meanY);
            down += dx * dx;
        }
        return down == 0 ? 0 : up / down * 3600;
    }

    public String report() {
        StringBuilder report = new StringBuilder("verdict: ").append(outcome).append('\n');
        failures.forEach(f -> report.append("  FAIL ").append(f).append('\n'));
        measures.forEach(m -> report.append("  ").append(m).append('\n'));
        return report.toString();
    }
}
