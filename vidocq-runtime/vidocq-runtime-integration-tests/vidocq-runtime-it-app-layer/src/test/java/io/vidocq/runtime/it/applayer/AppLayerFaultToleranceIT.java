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
package io.vidocq.runtime.it.applayer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MicroProfile Fault Tolerance 4.1 reads {@code mp.fault.tolerance.interceptor.priority} when the application starts.
 * A packaged application built with {@code vidocq:generate} freezes its build compatible extensions, so the priority
 * extension of Heisenberg must be the one that runs again at start: the key given to the launch, as a system property
 * or as an environment variable, orders the Fault Tolerance interceptor after an interceptor of priority 4500
 * (which then runs once, not once per attempt), and the launch without a key keeps the default 4010.
 *
 * <p>No other IT starts a packaged application with a key that a build compatible extension reads at start.</p>
 */
class AppLayerFaultToleranceIT {

    private static final String STARTED = "Vidocq - Started in";
    private static final String KEY = "mp.fault.tolerance.interceptor.priority";
    private static final String ENV_KEY = "MP_FAULT_TOLERANCE_INTERCEPTOR_PRIORITY";
    private static final String PRIORITY = "5000";
    private static final String ATTEMPTS = "attempts=4";

    @Test
    void theKeyOfTheLaunchOrdersTheInterceptorOfAFrozenPackagedApplication(@TempDir Path dir) throws Exception {
        Path project = Fixture.copy(dir).resolve("faulttolerance");
        Path build = Fixture.logs().resolve("faulttolerance-build.log");
        Fixture.awaitSuccess(Fixture.start(project, build, "package", "vidocq:package", "-DskipTests"), build,
                "vidocq:package");
        List<String> launcher = List.of("sh", distributionScript(project.resolve("target")).toString());

        // No key: Fault Tolerance keeps its priority 4010, the interceptor of priority 4500 runs once per attempt.
        assertCalls(launcher, "faulttolerance-default", Map.of(), "between=4");
        // The key as a system property of the JVM, and as an environment variable.
        assertCalls(launcher, "faulttolerance-property", Map.of("JAVA_OPTS", "-D" + KEY + "=" + PRIORITY), "between=1");
        assertCalls(launcher, "faulttolerance-environment", Map.of(ENV_KEY, PRIORITY), "between=1");
    }

    /** Starts the distribution with {@code launch} added to its environment and checks what the resource says. */
    private static void assertCalls(List<String> command, String name, Map<String, String> launch, String between)
            throws Exception {
        Path log = Fixture.logs().resolve(name + "-run.log");
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().remove("JAVA_OPTS");
        builder.environment().remove("JDK_JAVA_OPTIONS");
        builder.environment().putAll(launch);
        Process run = builder.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            Fixture.awaitLog(run, log, STARTED);
            HttpResponse<String> answer = Fixture.get(client, Fixture.served(log) + "/api/priority");
            assertEquals(200, answer.statusCode(), () -> name + ": " + answer.body());
            assertEquals(ATTEMPTS + " " + between, answer.body(), name);

            String out = Fixture.read(log);
            assertTrue(out.contains("frozen at build"), name + ": the extensions are frozen:\n" + out);
            assertTrue(out.contains("1 run at start: InterceptorPriorityExtension"),
                    name + ": one extension runs at start, the priority extension:\n" + out);
            assertFalse(out.contains("RUNTIME CODE GENERATION FALLBACK"), name + ": no fallback:\n" + out);
        } finally {
            Fixture.stop(run);
        }
    }

    /** The launch script of the distribution, the one {@code .sh} under a {@code bin}. */
    private static Path distributionScript(Path target) throws Exception {
        try (Stream<Path> files = Files.walk(target, 3)) {
            List<Path> scripts = files.filter(file -> file.getFileName().toString().endsWith(".sh")
                    && file.getParent().getFileName().toString().equals("bin")).toList();
            assertEquals(1, scripts.size(), () -> "one launch script expected under " + target + ": " + scripts);
            return scripts.getFirst();
        }
    }
}
