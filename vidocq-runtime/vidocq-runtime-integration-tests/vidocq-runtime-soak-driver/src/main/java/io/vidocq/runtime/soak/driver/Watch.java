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
 * Watches a run from the host it runs on, so that no other machine has to stay awake: an error, a failed sample or a
 * window without any request is reported with its sample, and each finished hour gives a line of medians, compared
 * with the first hour with the margins of a release run.
 */
final class Watch {

    private static final long HOUR = 3_600;

    private final List<Sample> current = new ArrayList<>();
    private List<Sample> first;
    private long currentHour;

    /** The lines to write once {@code sample} is taken. */
    List<String> add(Sample sample) {
        List<String> lines = new ArrayList<>();
        long of = sample.seconds() / HOUR;
        if (of > currentHour && !current.isEmpty()) {
            close(lines);
        }
        currentHour = of;
        current.add(sample);
        if (sample.get("errors") > 0) {
            lines.add(anomaly(sample, (long) sample.get("errors") + " errors"));
        }
        if (sample.has("sample_failed")) {
            lines.add(anomaly(sample, "the sample could not be taken"));
        }
        if (sample.has("requests") && sample.get("requests") == 0) {
            lines.add(anomaly(sample, "no request answered"));
        }
        return lines;
    }

    private void close(List<String> lines) {
        lines.add(Trends.hour(currentHour, current));
        if (first == null) {
            first = List.copyOf(current);
        } else {
            above("rss_kb", 16.0 * 1_024, "16 MiB", lines);
            above("live_heap", 2.0 * 1_024 * 1_024, "2 MiB", lines);
        }
        current.clear();
    }

    private void above(String name, double margin, String shown, List<String> lines) {
        double now = Trends.median(current, name);
        if (now > Trends.median(first, name) + margin) {
            lines.add(String.format(Locale.ROOT, "ANOMALY hour %d: %s %.0f, more than %s above hour 0",
                    currentHour, name, now, shown));
        }
    }

    private static String anomaly(Sample sample, String what) {
        return "ANOMALY at " + sample.seconds() + " s: " + what;
    }
}
