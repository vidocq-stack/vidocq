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
package io.vidocq.runtime.extensions.essentials.devconsole;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How the console asks the {@code vidocq:dev} reload loop for a swap: the request the plugin writes after a
 * recompile, written whole to the reload file in one move.
 */
class ReloadSignalTest {

    @TempDir
    Path dir;

    @Test
    void withoutTheReloadFileTheConsoleCannotAskForASwap() {
        assertFalse(ReloadSignal.of(null).available());
        assertFalse(ReloadSignal.of(" ").available());
        ReloadSignal none = ReloadSignal.of("");

        assertThrows(IllegalStateException.class, () -> none.swap("config override a.b"));
    }

    @Test
    void theRequestIsTheSwapTheCoreReadsWithItsReasonAndTheSessionsKept() {
        assertEquals("42\nswap config override greeting.message\nsessions keep\n",
                ReloadSignal.content(42, "config override greeting.message"));
    }

    @Test
    void aReasonThatWouldNotStayOnOneLineIsRefused() {
        for (String reason : List.of("a\nb", "a\u0085b", "a\u2028b", "a\u2029b", "a\u009Bb", "a\u202Eb")) {
            assertThrows(IllegalArgumentException.class, () -> ReloadSignal.content(1, reason), reason);
        }
    }

    @Test
    void aSwapReplacesTheFileWholeAndMovesItsTime() throws IOException {
        Path file = dir.resolve(".vidocq-dev-reload");
        Files.writeString(file, "0\n");
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_000));
        ReloadSignal signal = ReloadSignal.of(file.toString());

        assertTrue(signal.available());
        signal.swap("config reset greeting.message");

        List<String> lines = Files.readAllLines(file);
        assertEquals(List.of("swap config reset greeting.message", "sessions keep"), lines.subList(1, 3));
        assertTrue(Files.getLastModifiedTime(file).toMillis() > 1_000, "the loop polls the time of the file");
        try (Stream<Path> left = Files.list(dir)) {
            assertEquals(List.of(file), left.toList(), "no temporary file left");
        }
    }

    @Test
    void aSwapThatCannotBeWrittenFailsWithoutAFileLeftBehind() {
        Path missing = dir.resolve("gone").resolve(".vidocq-dev-reload");

        ReloadSignal signal = ReloadSignal.of(missing.toString());

        assertThrows(IOException.class, () -> signal.swap("config override a.b"));
        assertFalse(Files.exists(missing));
    }
}
