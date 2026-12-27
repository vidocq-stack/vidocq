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

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/** The CPU time of the compiler threads and of the threads named {@code java}, in clock ticks. */
final class ThreadTimes {

    private ThreadTimes() {
    }

    /** The columns of the threads under {@code tasks}, {@code /proc/self/task}; empty where there is none. */
    static Map<String, Long> read(Path tasks) throws IOException {
        Map<String, Long> ticks = new TreeMap<>();
        if (!Files.isDirectory(tasks)) {
            return ticks;
        }
        try (DirectoryStream<Path> threads = Files.newDirectoryStream(tasks)) {
            for (Path thread : threads) {
                add(thread, ticks);
            }
        }
        return ticks;
    }

    private static void add(Path thread, Map<String, Long> ticks) {
        try {
            String column = column(Files.readString(thread.resolve("comm")).strip());
            if (column == null) {
                return;
            }
            String stat = Files.readString(thread.resolve("stat"));
            // The name, between parentheses, may hold spaces: the fields are counted after it, from the state.
            String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
            ticks.merge(column, Long.parseLong(fields[11]) + Long.parseLong(fields[12]), Long::sum);
        } catch (IOException _) {
            // The thread ended since the directory was listed.
        }
    }

    private static String column(String name) {
        if (name.startsWith("C2 Compiler")) {
            return "cpu_c2_ticks";
        }
        if (name.startsWith("C1 Compiler")) {
            return "cpu_c1_ticks";
        }
        return name.equals("java") ? "cpu_java_ticks" : null;
    }
}
