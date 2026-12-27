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
 * spike decides nothing; the last tenth is judged the same way (latency apart), for a leak that starts late.
 */
public record Verdict(Outcome outcome, List<String> failures, List<String> measures) {

    public enum Outcome { PASSED, FAILED, INCONCLUSIVE }

    /** Fewer samples than this after the warm-up (10 minutes at one every 10 s) cannot show a trend. */
    private static final int MIN_SAMPLES = 60;

    private static final int MIN_POINTS = 6;

    private static final double KIB = 1024;
    private static final double MIB = KIB * KIB;
    private static final String SOCKETS = "sockets";
    private static final String LIVE_HEAP = "live_heap";
    private static final String AFTER_GC = "heap_after_gc";

    /** The listeners and the connection of the sampler; a run at rest holds 3 to 4. */
    private static final int MAX_IDLE_SOCKETS = 12;

    /** The end of the run judged on its own: a tenth of the points, between these two. */
    private static final int MIN_TAIL = 3;
    private static final int MAX_TAIL = 30;

    /** A measure and the margin its growth may take: a share of its start, plus a fixed amount. */
    private record Bound(String name, double share, double fixed) {
    }

    private static final List<Bound> OTHER_BOUNDS = List.of(
            new Bound("threads", 0.10, 8),
            new Bound("fds", 0.10, 16),
            new Bound(SOCKETS, 0.10, 16),
            new Bound("classes", 0.02, 200),
            new Bound("direct_bytes", 0.10, 8 * MIB),
            // Latency: twice the start, plus 5 ms
            new Bound("p99_us", 1.0, 5_000));

    /**
     * The margins a run judges the memory with. A nightly run is short and its resident set still rises; a release run
     * is judged on fixed, narrow ones.
     */
    public enum Margins {
        NIGHTLY("nightly margins: RSS +10 % + 48 MiB, live heap +10 % + 8 MiB", 0.10, 8, 48),
        RELEASE("release margins: RSS +16 MiB, live heap +2 MiB", 0, 2, 16);

        private final String label;
        private final double share;
        private final int heapMib;
        private final int residentMib;

        Margins(String label, double share, int heapMib, int residentMib) {
            this.label = label;
            this.share = share;
            this.heapMib = heapMib;
            this.residentMib = residentMib;
        }

        /** The bounds of the two memory measures; {@code rss_kb} is in KiB. */
        private List<Bound> memory() {
            return List.of(new Bound(LIVE_HEAP, share, heapMib * MIB),
                    new Bound("rss_kb", share, residentMib * KIB));
        }
    }

    /** The samples of a run judged with the margins of the nightly one. */
    public static Verdict of(List<Sample> samples, long warmUpSeconds) {
        return of(samples, warmUpSeconds, Margins.NIGHTLY);
    }

    public static Verdict of(List<Sample> samples, long warmUpSeconds, Margins margins) {
        List<String> failures = new ArrayList<>();
        List<String> measures = new ArrayList<>();
        List<Sample> loaded = samples.stream().filter(s -> !s.has("drained")).toList();

        // The last sample too: the answers that came after the last period, and whether the application still answers.
        count(samples, "errors", failures);
        count(samples, "sample_failed", failures);
        long stalls = loaded.stream().filter(s -> s.has("requests") && s.get("requests") == 0).count();
        if (stalls > 0) {
            failures.add("requests: " + stalls + " windows of 10 s without any request answered");
        }
        samples.stream().filter(s -> s.has("drained")).forEach(s -> {
            if (s.get("pool_active") > 0 || s.get("pool_waiting") > 0) {
                failures.add("pool_active: " + (int) s.get("pool_active") + " connections borrowed, "
                        + (int) s.get("pool_waiting") + " borrowers waiting once the load stopped");
            }
            if (s.get(SOCKETS) > MAX_IDLE_SOCKETS) {
                failures.add("sockets: " + (int) s.get(SOCKETS) + " still open once the load stopped");
            }
        });

        List<Sample> judged = loaded.stream().filter(s -> s.seconds() >= warmUpSeconds).toList();
        if (judged.stream().anyMatch(s -> s.has(LIVE_HEAP))) {
            measures.add("full collections forced during the load: live_heap is what the application keeps, the "
                    + "series does not show how the collector behaves on its own");
        } else {
            measures.add("no forced collection during the load: the memory kept is judged on the floor of "
                    + AFTER_GC);
            floor(judged, failures, measures);
        }
        measures.add(margins.label);
        for (Bound bound : margins.memory()) {
            growth(judged, bound, failures, measures);
        }
        for (Bound bound : OTHER_BOUNDS) {
            growth(judged, bound, failures, measures);
        }
        measures.addAll(Trends.slopes(loaded));
        measures.addAll(Trends.hourly(loaded));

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

    /**
     * The heap after a collection goes up and down with the age of the old generation: its lowest tenth is compared
     * between the two ends of the run, not its middle.
     */
    private static void floor(List<Sample> samples, List<String> failures, List<String> measures) {
        List<Sample> points = samples.stream().filter(s -> s.has(AFTER_GC)).toList();
        if (points.size() < MIN_POINTS) {
            measures.add(AFTER_GC + ": " + points.size() + " points, not judged");
            return;
        }
        int third = points.size() / 3;
        double start = low(points.subList(0, third));
        double end = low(points.subList(points.size() - third, points.size()));
        String line = String.format(Locale.ROOT, "%s floor: first third %.0f, last third %.0f", AFTER_GC, start, end);
        measures.add(line);
        if (end > start * 1.15 + 8 * MIB) {
            failures.add(line);
        }
    }

    private static double low(List<Sample> points) {
        double[] sorted = points.stream().mapToDouble(s -> s.get(AFTER_GC)).sorted().toArray();
        return sorted[sorted.length / 10];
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
        double limit = start * (1 + bound.share()) + bound.fixed();
        if (end > limit) {
            failures.add(line);
            return;
        }
        int tail = Math.clamp(points.size() / 10, MIN_TAIL, MAX_TAIL);
        double last = median(points.subList(points.size() - tail, points.size()), bound.name());
        if (!bound.name().equals("p99_us") && last > limit) {
            failures.add(String.format(Locale.ROOT, "%s: first third %.0f, end of the run %.0f",
                    bound.name(), start, last));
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
