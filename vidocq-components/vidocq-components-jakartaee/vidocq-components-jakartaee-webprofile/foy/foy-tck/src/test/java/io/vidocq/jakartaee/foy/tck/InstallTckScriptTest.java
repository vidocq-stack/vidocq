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
package io.vidocq.jakartaee.foy.tck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code install-tck.sh}, driven from a copy next to a fake {@code mvnw} that only logs its arguments, on a fake
 * bundle served from a {@code file://} URL: the three Servlet TCK artifacts go into the local repository the run
 * script reads ({@code .tck-repository} in the Foy folder, or {@code TCK_LOCAL_REPOSITORY}), with the shared
 * {@code ~/.m2/repository} as a read-only tail, never into {@code ~/.m2} itself (BUG-20261123-57). {@code HOME} is a
 * scratch folder. Nothing is downloaded or built.
 */
class InstallTckScriptTest {
    private static final String SCRIPT = "install-tck.sh";
    private static final String INVOCATION_END = "--invocation-end--";
    private static final List<String> TCK_ARTIFACTS = List.of(
            ".m2/repository/jakarta/tck/servlet-tck/6.1.0/servlet-tck-6.1.0.pom",
            ".m2/repository/jakarta/tck/servlet-tck-runtime/6.1.0/servlet-tck-runtime-6.1.0.jar",
            ".m2/repository/jakarta/tck/servlet-tck-util/6.1.0/servlet-tck-util-6.1.0.jar");

    @TempDir
    Path work;

    @Test
    void theTckIsInstalledIntoTheRepositoryTheRunScriptReads() throws Exception {
        List<String> log = install(Map.of(), 0);

        // The aggregator POM, the runtime jar, the util jar.
        assertEquals(3, occurrences(log, INVOCATION_END), String.join("\n", log));
        assertEquals(3, occurrences(log, "<-Dmaven.repo.local=" + work.resolve("checkout/.tck-repository") + ">"),
                String.join("\n", log));
        assertEquals(3, occurrences(log, "<-Dmaven.repo.local.tail=" + work.resolve("home/.m2/repository") + ">"),
                String.join("\n", log));
    }

    @Test
    void theEnvironmentMovesTheRepository() throws Exception {
        Path elsewhere = work.resolve("elsewhere");

        List<String> log = install(Map.of("TCK_LOCAL_REPOSITORY", elsewhere.toString()), 0);

        assertEquals(3, occurrences(log, "<-Dmaven.repo.local=" + elsewhere + ">"), String.join("\n", log));
    }

    @Test
    void aTckAlreadyInTheSharedRepositoryIsNotInstalledAgain() throws Exception {
        for (String artifact : TCK_ARTIFACTS) {
            Path file = work.resolve("home").resolve(artifact);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "artifact", StandardCharsets.UTF_8);
        }

        assertEquals(List.of(), install(Map.of(), 0));
    }

    @Test
    void aBundleWithAnotherSha256IsRefused() throws Exception {
        assertEquals(List.of(), install(Map.of("TCK_SHA256", "0".repeat(64)), 1));
    }

    /** Runs the copy and checks its exit status; returns the logged Maven arguments (none if Maven never ran). */
    private List<String> install(Map<String, String> environment, int expectedStatus)
            throws IOException, InterruptedException, NoSuchAlgorithmException {
        Path checkout = Files.createDirectories(work.resolve("checkout"));
        Path script = Files.copy(projectRoot().resolve(SCRIPT), checkout.resolve(SCRIPT),
                StandardCopyOption.REPLACE_EXISTING);
        Path mavenWrapper = checkout.resolve("mvnw");
        Files.writeString(mavenWrapper, """
                #!/bin/sh
                printf '<%s>\\n' "$@" >> "$MAVEN_ARGS_LOG"
                printf '%s\\n' '--invocation-end--' >> "$MAVEN_ARGS_LOG"
                """, StandardCharsets.UTF_8);
        assertTrue(mavenWrapper.toFile().setExecutable(true));
        Path zip = work.resolve("servlet-tck.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (String file : List.of("servlet-tck-6.1.0.pom", "servlet-tck-runtime-6.1.0.jar",
                    "servlet-tck-util-6.1.0.jar")) {
                out.putNextEntry(new ZipEntry("servlet-tck/artifacts/" + file));
                out.write(file.getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        Path home = Files.createDirectories(work.resolve("home"));
        Path argumentLog = work.resolve("maven-args.log");

        ProcessBuilder builder = new ProcessBuilder("/bin/bash", script.toString()).directory(work.toFile())
                .redirectErrorStream(true);
        builder.environment().remove("TCK_LOCAL_REPOSITORY");
        builder.environment().put("HOME", home.toString());
        builder.environment().put("MAVEN_ARGS_LOG", argumentLog.toString());
        builder.environment().put("TCK_URL", zip.toUri().toString());
        builder.environment().put("TCK_SHA256",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(zip))));
        builder.environment().putAll(environment);
        Process process = builder.start();
        String output;
        try (var in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        int status = process.waitFor();
        if (expectedStatus == 0) {
            assertEquals(0, status, output);
        } else {
            assertNotEquals(0, status, output);
            assertTrue(output.contains("SHA-256 mismatch"), output);
        }
        return Files.exists(argumentLog) ? Files.readAllLines(argumentLog) : List.of();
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
