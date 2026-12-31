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
package io.vidocq.jakartaee.mansart.transactions.tck;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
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
 * {@code ../install-tck.sh}, driven from a copy in a scratch Mansart folder, on a fake bundle served from a
 * {@code file://} URL, with a fake {@code mvn} first on the {@code PATH} that only logs its arguments: every
 * artifact is installed into the local repository the run script reads ({@code .tck-repository} in the Mansart
 * folder, or {@code TCK_LOCAL_REPOSITORY}), with the shared {@code ~/.m2/repository} as a read-only tail, never
 * into {@code ~/.m2} itself (BUG-20261123-57). Nothing is built or run.
 */
class InstallTckScriptTest {
    private static final String SCRIPT = "install-tck.sh";
    private static final String INVOCATION_END = "--invocation-end--";
    private static final String FAKE_MAVEN = """
            #!/bin/sh
            printf '<%s>\\n' "$@" >> "$MAVEN_ARGS_LOG"
            printf '%s\\n' '--invocation-end--' >> "$MAVEN_ARGS_LOG"
            """;

    @TempDir
    Path work;

    @Test
    void theTckIsInstalledIntoTheRepositoryOfTheMansartFolder() throws Exception {
        List<String> log = install(Map.of(), false);

        // jtatck.jar, then the three harness jars.
        assertThat(occurrences(log, INVOCATION_END)).as(String.join("\n", log)).isEqualTo(4);
        assertThat(occurrences(log, "<-Dmaven.repo.local=" + work.resolve("mansart/.tck-repository") + ">"))
                .as(String.join("\n", log)).isEqualTo(4);
        assertThat(occurrences(log, "<-Dmaven.repo.local.tail=" + work.resolve("home/.m2/repository") + ">"))
                .as(String.join("\n", log)).isEqualTo(4);
        assertThat(work.resolve("mansart/mansart-transactions/.tck-cache/transactions-tck/lib/jtatck.jar"))
                .exists();
    }

    @Test
    void theEnvironmentMovesTheRepository() throws Exception {
        Path elsewhere = work.resolve("elsewhere");

        List<String> log = install(Map.of("TCK_LOCAL_REPOSITORY", elsewhere.toString()), false);

        assertThat(occurrences(log, "<-Dmaven.repo.local=" + elsewhere + ">")).as(String.join("\n", log))
                .isEqualTo(4);
    }

    @Test
    void aTckAlreadyInTheSharedRepositoryIsNotInstalledAgain() throws Exception {
        install(Map.of(), false);
        Files.delete(work.resolve("maven-args.log"));
        Path installed = work.resolve(
                "home/.m2/repository/jakarta/transaction/jakarta.transaction-tck/2.0.1/jakarta.transaction-tck-2.0.1.jar");
        Files.createDirectories(installed.getParent());
        Files.writeString(installed, "jar", StandardCharsets.UTF_8);

        List<String> log = install(Map.of(), false);

        assertThat(log).isEmpty();
    }

    @Test
    void aBundleWithAnotherSha256IsRefused() throws Exception {
        assertThat(install(Map.of("TCK_SHA256", "0".repeat(64)), true)).isEmpty();
    }

    /** Runs the copy; returns the logged Maven arguments (none when the log does not exist). */
    private List<String> install(Map<String, String> environment, boolean expectFailure)
            throws IOException, InterruptedException, NoSuchAlgorithmException {
        Path folder = Files.createDirectories(work.resolve("mansart/mansart-transactions"));
        Path script = folder.resolve(SCRIPT);
        Files.copy(Path.of("..", SCRIPT), script, StandardCopyOption.REPLACE_EXISTING);
        Path zip = work.resolve("tck.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (String jar : List.of("jtatck", "tsharness", "sigtest", "javatest")) {
                out.putNextEntry(new ZipEntry("transactions-tck/lib/" + jar + ".jar"));
                out.write(jar.getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        Path home = Files.createDirectories(work.resolve("home"));
        Path bin = Files.createDirectories(work.resolve("bin"));
        Path maven = bin.resolve("mvn");
        Files.writeString(maven, FAKE_MAVEN, StandardCharsets.UTF_8);
        assertThat(maven.toFile().setExecutable(true)).isTrue();
        Path argumentLog = work.resolve("maven-args.log");

        ProcessBuilder builder = new ProcessBuilder("/bin/bash", script.toString()).directory(work.toFile())
                .redirectErrorStream(true);
        builder.environment().remove("TCK_LOCAL_REPOSITORY");
        builder.environment().put("HOME", home.toString());
        builder.environment().put("PATH", bin + File.pathSeparator + System.getenv("PATH"));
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
        if (expectFailure) {
            assertThat(status).as(output).isNotZero();
            assertThat(output).contains("SHA-256 mismatch");
        } else {
            assertThat(status).as(output).isZero();
        }
        return Files.exists(argumentLog) ? Files.readAllLines(argumentLog) : List.of();
    }

    private static long occurrences(List<String> log, String line) {
        return log.stream().filter(line::equals).count();
    }
}
