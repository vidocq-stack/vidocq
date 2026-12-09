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

import io.vidocq.runtime.core.ReloadRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * When a hot reload completed (spec §2.2): after each boot the child writes the stamp of the signal it answered to
 * {@code <reload file>.ready} ({@code VidocqDevReloadLoop.acknowledge} in the core). The tests of a main change wait
 * for that stamp, so they never overlap the reload. A reload that never answers — a boot that failed, a child that
 * died — never blocks the tests: they run after the timeout, or at once when the child is gone, with a warning.
 */
final class ReloadAck {

    /** The acknowledgement file's suffix; the core writes the same name. */
    static final String SUFFIX = ".ready";
    /** How often the acknowledgement is looked for. */
    static final long POLL_MILLIS = 100;
    /** The mode line of a swap: {@code swap} and its reason. */
    private static final String SWAP = "swap";

    private ReloadAck() {}

    static Path readyFile(Path reloadFile) {
        return reloadFile.resolveSibling(reloadFile.getFileName() + SUFFIX);
    }

    /** The stamp the child sees for the signal just written: the reload file's modification time. */
    static long stamp(Path reloadFile) throws IOException {
        return Files.getLastModifiedTime(reloadFile).toMillis();
    }

    /**
     * What to write for {@code content}: a redefinition written over a swap the child has not answered yet would lose
     * that swap, and the dev console asks for its swaps by this file (Vidocq/vidocq#1000): its override would be set,
     * the application not rebooted. That swap is then written again, with the redefinition's own first line, its
     * {@code nanoTime}; it loads the redefined classes from disk too. Any other content as it is, and so is a
     * redefinition when the file holds nothing pending, or cannot be read.
     */
    static String keepingAPendingSwap(Path reloadFile, String content) {
        if (!(ReloadRequest.parse(content) instanceof ReloadRequest.Redefine)) {
            return content;
        }
        try {
            long nanoTime = Long.parseLong(content.lines().findFirst().orElse("").strip());
            String pending = Files.readString(reloadFile, StandardCharsets.UTF_8);
            String[] lines = pending.split("\\R", -1);
            String mode = lines.length < 2 ? "" : lines[1].strip();
            boolean swap = mode.equals(SWAP) || mode.startsWith(SWAP + " ");
            if (!swap || acknowledged(reloadFile, stamp(reloadFile))) {
                return content;
            }
            return ReloadRequest.parse(pending).format(nanoTime);
        } catch (IOException | NumberFormatException _) {
            return content;
        }
    }

    /**
     * Whether the child acknowledged the signal {@code stamp}: its last boot answered it, or a later signal. The dev
     * console asks for a swap by the same file (Vidocq/vidocq#1000), and the boot that answers it runs this signal's
     * output too: the console changes no class.
     */
    static boolean acknowledged(Path reloadFile, long stamp) {
        try {
            return Long.parseLong(Files.readString(readyFile(reloadFile), StandardCharsets.UTF_8).strip()) >= stamp;
        } catch (IOException | NumberFormatException _) {
            return false;
        }
    }

    /**
     * Waits until the child acknowledged the signal {@code stamp}: what the next recompile of a hot swap session waits
     * for, so that the next request is classified against the output the child runs (design §2).
     *
     * @return {@code false} when the wait ran out or the child died first: the child's state is then unknown
     */
    static boolean await(Path reloadFile, long stamp, Duration timeout, BooleanSupplier childAlive)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!acknowledged(reloadFile, stamp)) {
            if (!childAlive.getAsBoolean() || System.nanoTime() >= deadline) {
                return false;
            }
            Thread.sleep(POLL_MILLIS);
        }
        return true;
    }

    /** The gate of the tests that follow the signal {@code stamp}. */
    static TestControl.ReadyGate gate(Path reloadFile, long stamp, Duration timeout, BooleanSupplier childAlive,
            Consumer<String> warn) {
        return abandoned -> {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                if (abandoned.getAsBoolean()) {
                    return false;
                }
                if (acknowledged(reloadFile, stamp)) {
                    return true;
                }
                if (!childAlive.getAsBoolean()) {
                    // Guards the first start as well as each reload: the application's own output, above,
                    // says why it stopped, and the next source change starts it again.
                    warn.accept("Tests: the application stopped before it was ready (its output above says"
                            + " why); it starts again on the next change. Running the tests anyway");
                    return true;
                }
                Thread.sleep(POLL_MILLIS);
            }
            warn.accept("Tests: the reload was not confirmed within " + timeout.toSeconds()
                    + " s; running the tests anyway");
            return true;
        };
    }
}
