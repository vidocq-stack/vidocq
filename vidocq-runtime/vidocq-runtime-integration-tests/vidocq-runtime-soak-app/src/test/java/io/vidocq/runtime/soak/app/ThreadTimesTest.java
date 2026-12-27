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
package io.vidocq.runtime.soak.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ThreadTimesTest {

    @TempDir
    Path tasks;

    /** A thread as {@code /proc/self/task} shows it: utime and stime are the 14th and 15th fields of stat. */
    private void thread(int id, String name, int user, int system) throws IOException {
        Path task = Files.createDirectory(tasks.resolve(Integer.toString(id)));
        Files.writeString(task.resolve("comm"), name + "\n");
        Files.writeString(task.resolve("stat"),
                id + " (" + name + ") S 0 1 1 0 -1 4194304 10 0 0 0 " + user + " " + system + " 0 0 20 0 44 0 100\n");
    }

    @Test
    void theCompilerAndJavaThreadsAreAddedUpByKind() throws IOException {
        thread(1, "java", 1, 1);
        thread(7, "java", 100, 40);
        thread(20, "C2 CompilerThre", 3_000, 500);
        thread(21, "C1 CompilerThre", 400, 30);
        thread(22, "C2 CompilerThre", 10, 5);
        thread(30, "GC Thread#0", 999, 999);

        assertEquals(Map.of("cpu_c1_ticks", 430L, "cpu_c2_ticks", 3_515L, "cpu_java_ticks", 142L),
                ThreadTimes.read(tasks));
    }

    @Test
    void aSystemWithoutProcGivesNothing() throws IOException {
        assertEquals(Map.of(), ThreadTimes.read(tasks.resolve("absent")));
    }
}
