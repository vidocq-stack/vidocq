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
import java.util.Arrays;
import java.util.List;

/** What was answered since the last sample: latencies, and the requests that failed. */
final class Window {

    private long[] latencies = new long[16_384];
    private int count;
    private int errors;
    private final List<String> messages = new ArrayList<>();

    synchronized void answered(long nanos) {
        if (count == latencies.length) {
            latencies = Arrays.copyOf(latencies, count * 2);
        }
        latencies[count++] = nanos;
    }

    synchronized void failed(String message) {
        errors++;
        // The first ones tell what happened; a broken run must not fill the memory of the driver.
        if (messages.size() < 100) {
            messages.add(message);
        }
    }

    synchronized List<String> drainMessages() {
        List<String> drained = List.copyOf(messages);
        messages.clear();
        return drained;
    }

    /** {@code sample} with the requests, errors and percentiles of this window, which starts again. */
    synchronized Sample drainInto(Sample sample) {
        Arrays.sort(latencies, 0, count);
        Sample filled = sample.with("requests", (double) count + errors)
                .with("errors", errors)
                .with("p50_us", percentile(0.50))
                .with("p99_us", percentile(0.99))
                .with("p999_us", percentile(0.999));
        count = 0;
        errors = 0;
        return filled;
    }

    /** Nearest rank, in microseconds; 0 for an empty window. */
    private double percentile(double share) {
        if (count == 0) {
            return 0;
        }
        int rank = (int) Math.ceil(share * count);
        return latencies[Math.max(0, rank - 1)] / 1_000.0;
    }
}
