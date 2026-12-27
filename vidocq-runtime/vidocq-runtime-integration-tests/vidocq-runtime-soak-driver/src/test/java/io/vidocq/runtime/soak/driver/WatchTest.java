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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WatchTest {

    private static final double MIB_IN_KB = 1024;

    private final Watch watch = new Watch();

    private static Sample sample(long minute, double rssMib) {
        return new Sample(minute * 60).with("requests", 5_000).with("errors", 0).with("rss_kb", rssMib * MIB_IN_KB);
    }

    private List<String> feed(int from, int to, double rssMib) {
        List<String> lines = new ArrayList<>();
        for (int minute = from; minute < to; minute++) {
            lines.addAll(watch.add(sample(minute, rssMib)));
        }
        return lines;
    }

    @Test
    void anErrorIsReportedAtOnce() {
        List<String> lines = watch.add(sample(1, 400).with("errors", 2));
        assertEquals(List.of("ANOMALY at 60 s: 2 errors"), lines);
    }

    @Test
    void aSampleThatFailedAndAWindowWithoutRequestAreReportedAtOnce() {
        assertEquals(List.of("ANOMALY at 60 s: the sample could not be taken"),
                watch.add(sample(1, 400).with("sample_failed", 1)));
        assertEquals(List.of("ANOMALY at 120 s: no request answered"),
                watch.add(sample(2, 400).with("requests", 0)));
    }

    @Test
    void eachFinishedHourGivesOneLineOfMedians() {
        assertTrue(feed(0, 60, 400).isEmpty());
        assertEquals(List.of("hour 0: errors 0, requests 5000, rss_kb 409600"), feed(60, 61, 400));
    }

    @Test
    void anHourAboveTheReleaseMarginOfTheFirstOneIsAnAnomaly() {
        feed(0, 120, 400);
        feed(120, 180, 417);
        List<String> lines = feed(180, 181, 417);
        assertTrue(lines.contains("ANOMALY hour 2: rss_kb 427008, more than 16 MiB above hour 0"), lines.toString());
    }
}
