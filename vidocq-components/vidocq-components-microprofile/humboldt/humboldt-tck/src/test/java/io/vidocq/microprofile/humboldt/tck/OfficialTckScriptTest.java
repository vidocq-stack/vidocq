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
package io.vidocq.microprofile.humboldt.tck;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * The official TCK run script, driven from a copy next to a fake {@code mvnw} that only logs its arguments: every
 * Maven call it makes (the reactor install, the smoke run) reads and writes a private local repository, with the
 * shared {@code ~/.m2/repository} as a read-only tail (BUG-20261123-57: an install into {@code ~/.m2} shadows the
 * published snapshot for every other build of the machine). Nothing is built and no TCK runs. TestNG, as every test
 * of this module.
 */
public class OfficialTckScriptTest {
    private static final String SCRIPT = "run-official-tck-telemetry-2.2.sh";
    private static final String INVOCATION_END = "--invocation-end--";
    private static final String SHARED_REPOSITORY = "<-Dmaven.repo.local.tail=" + System.getenv("HOME") + "/.m2/repository>";

    private Path work;

    @BeforeMethod
    public void createWorkDirectory() throws IOException {
        work = Files.createTempDirectory("humboldt-tck-script");
    }

    @AfterMethod(alwaysRun = true)
    public void deleteWorkDirectory() throws IOException {
        try (Stream<Path> paths = Files.walk(work)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    @Test
    public void theInstallAndTheRunUseARepositoryPrivateToTheCheckout() throws Exception {
        List<String> log = run(Map.of());

        assertEquals(occurrences(log, INVOCATION_END), 2, String.join("\n", log));
        assertEquals(occurrences(log, "<-Dmaven.repo.local=" + work.resolve("checkout/.tck-repository") + ">"), 2,
                String.join("\n", log));
        assertEquals(occurrences(log, SHARED_REPOSITORY), 2, String.join("\n", log));
    }

    @Test
    public void theEnvironmentCanMoveThePrivateRepository() throws Exception {
        Path elsewhere = work.resolve("elsewhere");

        List<String> log = run(Map.of("TCK_LOCAL_REPOSITORY", elsewhere.toString()));

        assertEquals(occurrences(log, "<-Dmaven.repo.local=" + elsewhere + ">"), 2, String.join("\n", log));
    }

    private List<String> run(Map<String, String> environment) throws IOException, InterruptedException {
        Path checkout = Files.createDirectories(work.resolve("checkout"));
        Path script = Files.copy(projectRoot().resolve(SCRIPT), checkout.resolve(SCRIPT));
        Path argumentLog = work.resolve("maven-args.log");
        Path mavenWrapper = checkout.resolve("mvnw");
        Files.writeString(mavenWrapper, """
                #!/bin/sh
                printf '<%s>\\n' "$@" >> "$MAVEN_ARGS_LOG"
                printf '%s\\n' '--invocation-end--' >> "$MAVEN_ARGS_LOG"
                """, StandardCharsets.UTF_8);
        assertTrue(mavenWrapper.toFile().setExecutable(true));

        ProcessBuilder builder = new ProcessBuilder("/bin/bash", script.toString()).directory(work.toFile())
                .redirectErrorStream(true);
        builder.environment().remove("TCK_LOCAL_REPOSITORY");
        builder.environment().put("MAVEN_ARGS_LOG", argumentLog.toString());
        builder.environment().putAll(environment);
        Process process = builder.start();
        String output;
        try (var in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(process.waitFor(), 0, output);
        return Files.readAllLines(argumentLog);
    }

    private static long occurrences(List<String> log, String line) {
        return log.stream().filter(line::equals).count();
    }

    private static Path projectRoot() throws IOException {
        Path userDirectory = Path.of(System.getProperty("user.dir"));
        for (Path candidate : List.of(userDirectory, userDirectory.resolve("..").normalize())) {
            if (Files.isRegularFile(candidate.resolve(SCRIPT))) {
                return candidate;
            }
        }
        throw new IOException("Cannot locate " + SCRIPT + " from " + userDirectory);
    }
}
