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
package io.vidocq.runtime.cli.update;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UpdatePlanTest {

    private static final String CENTRAL = "https://central/io/vidocq/runtime/vidocq-runtime-cli";
    private static final String SNAPSHOTS = "https://snapshots/io/vidocq/runtime/vidocq-runtime-cli";

    private final Map<String, String> remote = new HashMap<>();

    private UpdatePlan.Decision plan(String current, String marker) {
        return plan(current, marker, "");
    }

    private UpdatePlan.Decision plan(String current, String marker, String builtAt) {
        return UpdatePlan.plan(current, Optional.ofNullable(marker), builtAt,
                url -> Optional.ofNullable(remote.get(url)), CENTRAL, SNAPSHOTS);
    }

    private void release(String latest) {
        remote.put(CENTRAL + "/maven-metadata.xml",
                "<metadata><versioning><latest>" + latest + "</latest><release>" + latest
                        + "</release></versioning></metadata>");
    }

    private void snapshots(List<String> lines, String line, String zipValue) {
        StringBuilder versions = new StringBuilder();
        lines.forEach(v -> versions.append("<version>").append(v).append("</version>"));
        remote.put(SNAPSHOTS + "/maven-metadata.xml",
                "<metadata><versioning><versions>" + versions + "</versions></versioning></metadata>");
        remote.put(SNAPSHOTS + "/" + line + "/maven-metadata.xml", """
                <metadata><versioning><snapshotVersions>
                  <snapshotVersion><extension>jar</extension><value>%1$s</value></snapshotVersion>
                  <snapshotVersion>
                    <classifier>cli</classifier>
                    <extension>zip</extension>
                    <value>%1$s</value>
                    <updated>20261006103352</updated>
                  </snapshotVersion>
                </snapshotVersions></versioning></metadata>
                """.formatted(zipValue));
    }

    @Test
    void releaseMovesToANewerRelease() {
        release("0.4.0");

        var update = assertInstanceOf(UpdatePlan.Update.class, plan("0.3.0", null));
        assertEquals("0.4.0", update.version());
        assertEquals(CENTRAL + "/0.4.0/vidocq-runtime-cli-0.4.0-cli.zip", update.zipUrl());
    }

    @Test
    void releaseComparesVersionsNumerically() {
        release("0.9.0");

        assertInstanceOf(UpdatePlan.UpToDate.class, plan("0.10.0", null));
        assertInstanceOf(UpdatePlan.UpToDate.class, plan("0.9.0", null));
    }

    /**
     * BUG-20270101-56: the qualifier was dropped, so {@code 1.0.0-RC1}, {@code 1.0.0} and {@code 1.0.0-RC2} compared
     * equal. The order is Maven's: a pre-release before its release, a SNAPSHOT before what it builds, the numbers
     * of a qualifier compared as numbers.
     */
    @Test
    void versionsAreOrderedAsMavenOrdersThem() {
        List<String> ascending = List.of("0.9.0", "1.0.0-alpha1", "1.0.0-beta2", "1.0.0-M3", "1.0.0-RC1-SNAPSHOT",
                "1.0.0-RC1", "1.0.0-RC2", "1.0.0-RC10", "1.0.0-SNAPSHOT", "1.0.0", "1.0.1-SNAPSHOT", "1.0.1",
                "1.10.0");
        for (int i = 0; i < ascending.size(); i++) {
            for (int j = 0; j < ascending.size(); j++) {
                String a = ascending.get(i);
                String b = ascending.get(j);
                assertEquals(Integer.signum(Integer.compare(i, j)), Integer.signum(UpdatePlan.compare(a, b)),
                        a + " against " + b);
            }
        }
        assertEquals(0, UpdatePlan.compare("1.0", "1.0.0"));
        assertEquals(0, UpdatePlan.compare("1.0.0-rc1", "1.0.0-RC1"));
        assertEquals(0, UpdatePlan.compare("1.0.0-CR1", "1.0.0-RC1"));
        assertTrue(UpdatePlan.compare("1.0.0-acme", "1.0.0") > 0, "an unknown qualifier follows the release");
    }

    /** BUG-20270101-56: {@code vidocq update} on the release candidate moves to the release, and to the next one. */
    @Test
    void aReleaseCandidateMovesToTheReleaseOrTheNextCandidate() {
        release("1.0.0");
        assertEquals("1.0.0", assertInstanceOf(UpdatePlan.Update.class, plan("1.0.0-RC1", null)).version());

        release("1.0.0-RC2");
        assertEquals("1.0.0-RC2", assertInstanceOf(UpdatePlan.Update.class, plan("1.0.0-RC1", null)).version());
        assertInstanceOf(UpdatePlan.UpToDate.class, plan("1.0.0", null));
        assertInstanceOf(UpdatePlan.UpToDate.class, plan("1.0.0-RC2", null));
    }

    @Test
    void snapshotIsUpToDateWhenItsInstalledBuildIsTheLatest() {
        snapshots(List.of("0.3.0-SNAPSHOT", "0.4.0-SNAPSHOT"), "0.4.0-SNAPSHOT", "0.4.0-20261006.103352-63");

        assertInstanceOf(UpdatePlan.UpToDate.class, plan("0.4.0-SNAPSHOT", "0.4.0-20261006.103352-63"));
    }

    @Test
    void snapshotTakesANewerBuildOfItsLine() {
        snapshots(List.of("0.4.0-SNAPSHOT"), "0.4.0-SNAPSHOT", "0.4.0-20261006.103352-63");

        var update = assertInstanceOf(UpdatePlan.Update.class, plan("0.4.0-SNAPSHOT", "0.4.0-20261001.212424-62"));
        assertEquals("0.4.0-SNAPSHOT", update.version());
        assertEquals(SNAPSHOTS + "/0.4.0-SNAPSHOT/vidocq-runtime-cli-0.4.0-20261006.103352-63-cli.zip",
                update.zipUrl());
        assertEquals(Optional.of("0.4.0-20261006.103352-63"), update.build());
    }

    @Test
    void snapshotWithoutAnInstalledBuildMarkerTakesAPublishedBuildNewerThanItself() {
        snapshots(List.of("0.4.0-SNAPSHOT"), "0.4.0-SNAPSHOT", "0.4.0-20261006.103352-63");

        assertInstanceOf(UpdatePlan.Update.class, plan("0.4.0-SNAPSHOT", null, "2026-10-06T09:00:00Z"));
        assertInstanceOf(UpdatePlan.Update.class, plan("0.4.0-SNAPSHOT", null, ""));
    }

    @Test
    void snapshotBuiltLocallyAfterThePublishedBuildIsNotDowngraded() {
        snapshots(List.of("0.4.0-SNAPSHOT"), "0.4.0-SNAPSHOT", "0.4.0-20261006.103352-63");

        assertInstanceOf(UpdatePlan.UpToDate.class, plan("0.4.0-SNAPSHOT", null, "2026-10-06T10:56:47Z"));
    }

    @Test
    void snapshotMovesToAHigherSnapshotLine() {
        snapshots(List.of("0.4.0-SNAPSHOT", "0.10.0-SNAPSHOT", "0.5.0-SNAPSHOT"), "0.10.0-SNAPSHOT",
                "0.10.0-20261107.080000-1");

        var update = assertInstanceOf(UpdatePlan.Update.class, plan("0.4.0-SNAPSHOT", "anything"));
        assertEquals("0.10.0-SNAPSHOT", update.version());
    }

    @Test
    void unreachableRepositoryIsReported() {
        var unavailable = assertInstanceOf(UpdatePlan.Unavailable.class, plan("0.3.0", null));
        assertTrue(unavailable.reason().contains(CENTRAL + "/maven-metadata.xml"), unavailable.reason());
    }

    @Test
    void snapshotLineWithoutACliZipIsReported() {
        snapshots(List.of("0.4.0-SNAPSHOT"), "0.4.0-SNAPSHOT", "x");
        remote.put(SNAPSHOTS + "/0.4.0-SNAPSHOT/maven-metadata.xml", "<metadata/>");

        assertInstanceOf(UpdatePlan.Unavailable.class, plan("0.4.0-SNAPSHOT", null));
    }

    private UpdatePlan.Decision plan(String current, String marker, UpdatePlan.Channel channel) {
        return UpdatePlan.plan(current, Optional.ofNullable(marker), "",
                url -> Optional.ofNullable(remote.get(url)), CENTRAL, SNAPSHOTS, channel);
    }

    @Test
    void releaseChannelMovesASnapshotToTheLatestRelease() {
        release("0.3.0");

        var update = assertInstanceOf(UpdatePlan.Update.class,
                plan("0.4.0-SNAPSHOT", "20261006.103352-3", UpdatePlan.Channel.RELEASE));
        assertEquals("0.3.0", update.version());
        assertEquals(CENTRAL + "/0.3.0/vidocq-runtime-cli-0.3.0-cli.zip", update.zipUrl());
        assertTrue(update.build().isEmpty());
    }

    @Test
    void releaseChannelOnTheLatestReleaseIsUpToDate() {
        release("0.3.0");

        assertInstanceOf(UpdatePlan.UpToDate.class, plan("0.3.0", null, UpdatePlan.Channel.RELEASE));
    }

    @Test
    void releaseChannelOnAReleaseBehavesAsDefault() {
        release("0.4.0");

        assertEquals(plan("0.3.0", null), plan("0.3.0", null, UpdatePlan.Channel.RELEASE));
    }

    @Test
    void releaseChannelReportsAnUnreachableRepository() {
        assertInstanceOf(UpdatePlan.Unavailable.class,
                plan("0.4.0-SNAPSHOT", null, UpdatePlan.Channel.RELEASE));
    }

    @Test
    void snapshotChannelMovesAReleaseToTheLatestSnapshot() {
        snapshots(List.of("0.4.0-SNAPSHOT"), "0.4.0-SNAPSHOT", "0.4.0-20261006.103352-3");

        var update = assertInstanceOf(UpdatePlan.Update.class,
                plan("0.4.0", null, UpdatePlan.Channel.SNAPSHOT));
        assertEquals("0.4.0-SNAPSHOT", update.version());
        assertEquals(Optional.of("0.4.0-20261006.103352-3"), update.build());
    }

    @Test
    void snapshotChannelOnASnapshotBehavesAsDefault() {
        snapshots(List.of("0.4.0-SNAPSHOT"), "0.4.0-SNAPSHOT", "0.4.0-20261006.103352-3");

        assertEquals(plan("0.4.0-SNAPSHOT", null), plan("0.4.0-SNAPSHOT", null, UpdatePlan.Channel.SNAPSHOT));
    }

    @Test
    void snapshotChannelReportsAnUnreachableRepository() {
        assertInstanceOf(UpdatePlan.Unavailable.class, plan("0.3.0", null, UpdatePlan.Channel.SNAPSHOT));
    }

    @Test
    void defaultChannelKeepsTheInstalledOne() {
        release("0.4.0");

        assertEquals(plan("0.3.0", null), plan("0.3.0", null, UpdatePlan.Channel.INSTALLED));
    }

    @Test
    void channelFlagsAndSelection() {
        assertEquals("", UpdatePlan.Channel.INSTALLED.flag());
        assertEquals(" --release", UpdatePlan.Channel.RELEASE.flag());
        assertEquals(" --snapshot", UpdatePlan.Channel.SNAPSHOT.flag());
        assertEquals(UpdatePlan.Channel.INSTALLED, UpdatePlan.Channel.of(false, false));
        assertEquals(UpdatePlan.Channel.RELEASE, UpdatePlan.Channel.of(true, false));
        assertEquals(UpdatePlan.Channel.SNAPSHOT, UpdatePlan.Channel.of(false, true));
    }

    @Test
    void releaseChannelFromASnapshotOnTheSameVersionStillSwitches() {
        release("0.4.0");

        var update = assertInstanceOf(UpdatePlan.Update.class,
                plan("0.4.0-SNAPSHOT", null, UpdatePlan.Channel.RELEASE));
        assertEquals("0.4.0", update.version());
    }
}
