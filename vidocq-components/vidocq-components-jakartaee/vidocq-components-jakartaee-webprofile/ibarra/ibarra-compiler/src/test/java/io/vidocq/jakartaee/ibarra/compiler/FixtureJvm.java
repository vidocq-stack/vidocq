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
package io.vidocq.jakartaee.ibarra.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Runs a fixture JVM to its end and returns what it printed.
 *
 * <p>A fixture JVM has nothing to wait for but its own work, so the test waits for it to exit,
 * whatever the load of the machine. The only bound is {@link #HANG_GUARD}, which turns a hang into
 * a failure that carries a thread dump instead of a build stalled until the CI job's own timeout.
 * The fixtures themselves wait without a bound: a bounded {@code Future.get} inside a fixture never
 * ended a hang early, since the executor's {@code close()} still waits for the stuck task.
 */
final class FixtureJvm {

    /**
     * Only a hang reaches this bound. A fixture JVM takes about 1 s on an idle machine, and at most
     * 4.7 s when 240 of them ran 16 at a time beside 16 busy loops on 16 CPUs (one fixture JVM took
     * over 30 s once in a full {@code -T 1C} build, which the former 30 s bound reported as a
     * failure). Five minutes leaves two orders of magnitude above the worst measured run.
     */
    static final Duration HANG_GUARD = Duration.ofMinutes(5);

    private FixtureJvm() {
    }

    /**
     * Starts the fixture, its standard output and error written to {@code log}, waits for its end
     * and returns the log once the fixture has exited with status 0.
     */
    static String run(ProcessBuilder fixture, Path log) throws IOException, InterruptedException {
        var process = fixture.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!process.waitFor(HANG_GUARD.toMillis(), TimeUnit.MILLISECONDS)) {
            String threads = threadDump(process);
            process.destroyForcibly().waitFor();
            fail("fixture JVM still running after " + HANG_GUARD + "\n" + Files.readString(log) + "\n" + threads);
        }
        String output = Files.readString(log);
        assertEquals(0, process.exitValue(), output);
        return output;
    }

    private static String threadDump(Process process) throws IOException, InterruptedException {
        var jcmd = Path.of(System.getProperty("java.home"), "bin", "jcmd");
        if (!Files.isExecutable(jcmd)) return "(no jcmd to print the fixture's threads)";
        var dump = new ProcessBuilder(jcmd.toString(), Long.toString(process.pid()), "Thread.print")
                .redirectErrorStream(true).start();
        // Read before waiting, so a large dump cannot fill the pipe and block jcmd.
        String threads = new String(dump.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        dump.waitFor();
        return threads;
    }
}
