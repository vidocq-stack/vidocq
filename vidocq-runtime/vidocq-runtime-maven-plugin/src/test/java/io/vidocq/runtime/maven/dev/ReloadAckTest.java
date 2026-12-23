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
package io.vidocq.runtime.maven.dev;

import io.vidocq.runtime.maven.TestThreads;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
class ReloadAckTest {

    private final List<String> warnings = new CopyOnWriteArrayList<>();

    @Test
    void theReadyFileIsTheReloadFilesSibling() {
        assertEquals(Path.of("target/.vidocq-dev-reload.ready"),
                ReloadAck.readyFile(Path.of("target/.vidocq-dev-reload")));
    }

    @Test
    void theGateOpensWhenTheBootAnswersThisStamp(@TempDir Path dir) throws Exception {
        Path reload = dir.resolve(".vidocq-dev-reload");
        Files.writeString(ReloadAck.readyFile(reload), "41\n");
        Thread waiting = Thread.currentThread();
        Thread.ofPlatform().start(() -> {
            try {
                TestThreads.awaitState(waiting, Thread.State.TIMED_WAITING); // the gate read 41 and waits
                Files.writeString(ReloadAck.readyFile(reload), "42\n");
            } catch (Exception _) {
                // the test fails on its timeout
            }
        });

        assertTrue(ReloadAck.gate(reload, 42, Duration.ofSeconds(5), () -> true, warnings::add)
                .await(() -> false));
        assertEquals(List.of(), warnings);
    }

    /**
     * The dev console asks the child for a swap itself, by the same file (Vidocq/vidocq#1000): the boot that answers it
     * writes a later stamp, and runs this request's output too, since the console changes no class. The plugin's
     * next recompile must not wait two minutes for a stamp the file no longer holds.
     */
    @Test
    void aBootThatAnsweredALaterSignalAnswersThisOneToo(@TempDir Path dir)
            throws IOException, InterruptedException {
        Path reload = dir.resolve(".vidocq-dev-reload");
        Files.writeString(ReloadAck.readyFile(reload), "43\n");

        assertTrue(ReloadAck.acknowledged(reload, 42));
        assertTrue(ReloadAck.await(reload, 42, Duration.ofSeconds(5), () -> true));
        assertFalse(ReloadAck.acknowledged(reload, 44));
        Files.writeString(ReloadAck.readyFile(reload), "not a stamp\n");
        assertFalse(ReloadAck.acknowledged(reload, 42));
    }

    /**
     * A redefinition written over a swap the child has not read yet would lose that swap: the dev console's override
     * set its property and said the application reloads, and the loop would only redefine a class (#1000). The
     * pending swap is written again instead, with the new stamp; it loads the redefined classes from disk too.
     */
    @Test
    void aRedefinitionWrittenOverAPendingSwapKeepsTheSwap(@TempDir Path dir) throws IOException {
        Path reload = dir.resolve(".vidocq-dev-reload");
        String redefine = "200\nredefine\na.A run\n";
        Files.writeString(reload, "100\nswap config override greeting.message\nsessions keep\n");
        // the stamp of a signal is the time of the reload file, which the child writes back once it answered it
        long pending = ReloadAck.stamp(reload);
        Files.writeString(ReloadAck.readyFile(reload), (pending - 1) + "\n");

        assertEquals("200\nswap config override greeting.message\nsessions keep\n",
                ReloadAck.keepingAPendingSwap(reload, redefine));

        Files.writeString(ReloadAck.readyFile(reload), pending + "\n");
        assertEquals(redefine, ReloadAck.keepingAPendingSwap(reload, redefine), "answered: nothing pending");
        Files.writeString(ReloadAck.readyFile(reload), (pending - 1) + "\n");
        assertEquals("200\nswap\n", ReloadAck.keepingAPendingSwap(reload, "200\nswap\n"), "a swap is kept");
        assertEquals("x\nredefine\na.A run\n", ReloadAck.keepingAPendingSwap(reload, "x\nredefine\na.A run\n"),
                "a redefinition without a stamp is written as it is");
        Files.writeString(reload, "0\n");
        assertEquals(redefine, ReloadAck.keepingAPendingSwap(reload, redefine), "the first start's signal");
        assertEquals(redefine, ReloadAck.keepingAPendingSwap(dir.resolve("none"), redefine), "no file");
    }

    @Test
    void aNewerChangeAbandonsTheWait(@TempDir Path dir) throws Exception {
        assertFalse(ReloadAck.gate(dir.resolve(".vidocq-dev-reload"), 42, Duration.ofSeconds(5), () -> true,
                warnings::add).await(() -> true));
    }

    @Test
    void noAnswerInTimeRunsTheTestsAnywayWithAWarning(@TempDir Path dir) throws Exception {
        assertTrue(ReloadAck.gate(dir.resolve(".vidocq-dev-reload"), 42, Duration.ofMillis(300), () -> true,
                warnings::add).await(() -> false));
        assertEquals(1, warnings.size());
    }

    @Test
    void aChildThatDiedRunsTheTestsAnywayWithAWarning(@TempDir Path dir) throws Exception {
        assertTrue(ReloadAck.gate(dir.resolve(".vidocq-dev-reload"), 42, Duration.ofSeconds(5), () -> false,
                warnings::add).await(() -> false));
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("stopped"), warnings.toString());
    }

    @Test
    void aChildThatDiedIsReportedDownUntilTheNextChangeWithoutSpeakingOfAReload(@TempDir Path dir)
            throws Exception {
        // The same gate guards the first start: "reload" would be wrong there, and the developer must
        // learn that the application is down until the next change starts it again.
        ReloadAck.gate(dir.resolve(".vidocq-dev-reload"), 42, Duration.ofSeconds(5), () -> false, warnings::add)
                .await(() -> false);
        String warning = warnings.getFirst();
        assertFalse(warning.contains("reload"), warning);
        assertTrue(warning.contains("next change"), warning);
    }
}
