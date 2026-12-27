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
import java.util.Map;
import java.util.function.IntToDoubleFunction;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerdictTest {

    private static final int SAMPLES = 180;

    /** One sample every 10 s; the column {@code name} follows {@code values}, the rest is flat and healthy. */
    private static List<Sample> run(String name, IntToDoubleFunction values) {
        List<Sample> samples = new ArrayList<>();
        for (int i = 0; i < SAMPLES; i++) {
            Sample sample = new Sample(i * 10L)
                    .with("requests", 5_000)
                    .with("errors", 0)
                    .with("p99_us", 4_000)
                    .with("rss_kb", 400_000)
                    .with("threads", 40)
                    .with("fds", 90)
                    .with("sockets", 40)
                    .with("classes", 9_000)
                    .with("direct_bytes", 1_000_000);
            if (i % 6 == 0) {
                sample = sample.with("live_heap", 60_000_000);
            }
            if (name != null && (!name.equals("live_heap") || i % 6 == 0)) {
                sample = sample.with(name, values.applyAsDouble(i));
            }
            samples.add(sample);
        }
        return samples;
    }

    private static Verdict judge(List<Sample> samples) {
        return Verdict.of(samples, 300);
    }

    private static void assertFailsOn(String word, Verdict verdict) {
        assertEquals(Verdict.Outcome.FAILED, verdict.outcome(), verdict.report());
        assertTrue(verdict.failures().stream().anyMatch(f -> f.contains(word)), verdict.report());
    }

    @Test
    void aFlatRunWithoutErrorPasses() {
        Verdict verdict = judge(run(null, null));
        assertEquals(Verdict.Outcome.PASSED, verdict.outcome(), verdict.report());
    }

    @Test
    void aLiveHeapThatKeepsGrowingFails() {
        assertFailsOn("live_heap", judge(run("live_heap", i -> 60_000_000 + i * 200_000.0)));
    }

    @Test
    void descriptorsThatKeepGrowingFail() {
        assertFailsOn("fds", judge(run("fds", i -> 90 + i)));
    }

    @Test
    void growthDuringTheWarmUpOnlyIsIgnored() {
        Verdict verdict = judge(run("rss_kb", i -> i < 30 ? 100_000 + i * 10_000.0 : 400_000));
        assertEquals(Verdict.Outcome.PASSED, verdict.outcome(), verdict.report());
    }

    @Test
    void oneErrorFailsEvenDuringTheWarmUp() {
        assertFailsOn("errors", judge(run("errors", i -> i == 2 ? 1 : 0)));
    }

    @Test
    void aWindowWithoutAnyRequestFails() {
        assertFailsOn("requests", judge(run("requests", i -> i == 100 ? 0 : 5_000)));
    }

    @Test
    void aSampleThatCouldNotBeTakenFails() {
        assertFailsOn("sample", judge(run("sample_failed", i -> i == 100 ? 1 : 0)));
    }

    @Test
    void latencyThatDegradesFails() {
        assertFailsOn("p99_us", judge(run("p99_us", i -> i < 100 ? 4_000 : 40_000)));
    }

    @Test
    void aConnectionStillBorrowedOnceTheLoadStoppedFails() {
        List<Sample> samples = run(null, null);
        samples.add(new Sample(SAMPLES * 10L).with("drained", 1).with("pool_active", 1));
        assertFailsOn("pool_active", judge(samples));
    }

    @Test
    void whatFailsInTheLastSampleFailsTheRun() {
        List<Sample> errors = run(null, null);
        errors.add(new Sample(SAMPLES * 10L).with("drained", 1).with("errors", 1));
        assertFailsOn("errors", judge(errors));

        List<Sample> unread = run(null, null);
        unread.add(new Sample(SAMPLES * 10L).with("drained", 1).with("sample_failed", 1));
        assertFailsOn("sample", judge(unread));
    }

    @Test
    void aLeakThatStartsLateInTheRunFails() {
        assertFailsOn("live_heap", judge(run("live_heap", i -> i < 150 ? 60_000_000 : 60_000_000 + (i - 150) * 2e6)));
    }

    @Test
    void socketsStillOpenOnceTheLoadStoppedFail() {
        List<Sample> samples = run(null, null);
        samples.add(new Sample(SAMPLES * 10L).with("drained", 1).with("sockets", 30));
        assertFailsOn("sockets", judge(samples));
    }

    @Test
    void aRunTooShortToJudgeIsNotAPass() {
        Verdict verdict = judge(run(null, null).subList(0, 40));
        assertEquals(Verdict.Outcome.INCONCLUSIVE, verdict.outcome(), verdict.report());
    }

    /** A run without forced collections: no live heap, and a heap after collection that goes up and down. */
    private static List<Sample> natural(IntToDoubleFunction afterGc) {
        return run(null, null).stream()
                .map(s -> new Sample(s.seconds(), s.values().entrySet().stream()
                        .filter(e -> !e.getKey().equals("live_heap"))
                        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)))
                        .with("heap_after_gc", afterGc.applyAsDouble((int) (s.seconds() / 10))))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Test
    void theSawToothOfAnUnforcedHeapPasses() {
        Verdict verdict = judge(natural(i -> 40e6 + (i % 40) * 2e6));
        assertEquals(Verdict.Outcome.PASSED, verdict.outcome(), verdict.report());
        assertTrue(verdict.report().contains("no forced collection"), verdict.report());
    }

    @Test
    void anUnforcedHeapWhoseFloorRisesFails() {
        assertFailsOn("heap_after_gc", judge(natural(i -> 40e6 + i * 0.4e6 + (i % 40) * 2e6)));
    }

    @Test
    void theReportSaysThatCollectionsWereForced() {
        Verdict verdict = judge(run(null, null));
        assertTrue(verdict.report().contains("full collections forced"), verdict.report());
    }

    private static final double MIB_IN_KB = 1024;
    private static final double MIB = 1024 * 1024;

    private static Verdict release(List<Sample> samples) {
        return Verdict.of(samples, 300, Verdict.Margins.RELEASE);
    }

    @Test
    void aReleaseRunFailsOnResidentMemoryThatGrowsBySeventeenMebibytes() {
        List<Sample> samples = run("rss_kb", i -> i < 90 ? 400_000 : 400_000 + 17 * MIB_IN_KB);
        assertFailsOn("rss_kb", release(samples));
        assertEquals(Verdict.Outcome.PASSED, judge(samples).outcome(), judge(samples).report());
    }

    @Test
    void aReleaseRunAcceptsResidentMemoryThatGrowsByFifteenMebibytes() {
        Verdict verdict = release(run("rss_kb", i -> i < 90 ? 400_000 : 400_000 + 15 * MIB_IN_KB));
        assertEquals(Verdict.Outcome.PASSED, verdict.outcome(), verdict.report());
    }

    @Test
    void aReleaseRunFailsOnALiveHeapThatGrowsByMoreThanTwoMebibytes() {
        List<Sample> samples = run("live_heap", i -> i < 90 ? 60_000_000 : 60_000_000 + 2.1 * MIB);
        assertFailsOn("live_heap", release(samples));
        assertEquals(Verdict.Outcome.PASSED, judge(samples).outcome(), judge(samples).report());
    }

    @Test
    void theReportNamesTheMarginsItJudgedWith() {
        assertTrue(release(run(null, null)).report().contains("release margins"));
        assertTrue(judge(run(null, null)).report().contains("nightly margins"));
    }

    /** {@code hours} hours of samples, one a minute, with a resident set that {@code rss} gives in MiB. */
    private static List<Sample> longRun(int hours, IntToDoubleFunction rss) {
        List<Sample> samples = new ArrayList<>();
        for (int minute = 0; minute < hours * 60; minute++) {
            samples.add(new Sample(minute * 60L)
                    .with("requests", 5_000)
                    .with("rss_kb", rss.applyAsDouble(minute) * MIB_IN_KB)
                    .with("live_heap", 10 * MIB));
        }
        return samples;
    }

    @Test
    void theReportGivesTheMediansOfEveryHour() {
        String report = release(longRun(3, m -> m < 60 ? 400 : 401)).report();
        assertTrue(report.contains("hour 0: live_heap 10485760, requests 5000, rss_kb 409600"), report);
        assertTrue(report.contains("hour 2: live_heap 10485760, requests 5000, rss_kb 410624"), report);
    }

    @Test
    void aSlopeAboveItsThresholdIsFlaggedAndFailsNothing() {
        Verdict verdict = release(longRun(8, m -> 400 + m / 30.0));
        assertEquals(Verdict.Outcome.PASSED, verdict.outcome(), verdict.report());
        assertTrue(verdict.report().contains(
                "slope from +4 h rss_kb: +2.000 MiB/h, upper bound 2.000, ABOVE 1.5 (indicator only)"),
                verdict.report());
        assertTrue(verdict.report().contains(
                "slope from +4 h live_heap: +0.000 MiB/h, upper bound 0.000, under 0.15 (indicator only)"),
                verdict.report());
    }

    @Test
    void aRunThatEndsBeforeTheFifthHourHasNoSlopeIndicator() {
        String report = release(longRun(4, m -> 400)).report();
        assertFalse(report.contains("slope from +4 h"), report);
    }

    @Test
    void theSeriesReadsBackFromItsCsv() {
        List<Sample> samples = run(null, null);
        List<Sample> read = Sample.parseCsv(Sample.toCsv(samples));
        assertEquals(samples, read);
    }
}
