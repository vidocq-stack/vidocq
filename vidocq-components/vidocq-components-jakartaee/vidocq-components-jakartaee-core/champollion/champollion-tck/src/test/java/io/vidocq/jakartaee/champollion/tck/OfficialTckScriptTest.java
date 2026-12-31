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
package io.vidocq.jakartaee.champollion.tck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The JSON-P and JSON-B run scripts and {@code install-tck.sh}, driven from copies next to a fake {@code mvnw}, with a fake {@code mvn} first on
 * the {@code PATH}, both of which only log their arguments: every Maven call they make (the reactor install, the
 * runs) reads and writes a private local repository, with the shared {@code ~/.m2/repository} as a read-only tail
 * (BUG-20261123-57: an install into {@code ~/.m2} shadows the published snapshot for every other build of the
 * machine). {@code HOME} is a scratch folder holding placeholders of the two TCK jars the scripts look for. Nothing
 * is built or run.
 */
class OfficialTckScriptTest {
    private static final String JSONP_SCRIPT = "run-official-tck-jsonp-2.1.sh";
    private static final String JSONB_SCRIPT = "run-official-tck-jsonb-3.0.sh";
    private static final String INSTALL_SCRIPT = "install-tck.sh";
    private static final List<String> TCK_JARS = List.of(
            ".m2/repository/jakarta/json/jakarta.json-tck-tests/2.1.1/jakarta.json-tck-tests-2.1.1.jar",
            ".m2/repository/jakarta/json/bind/jakarta.json.bind-tck/3.0.0/jakarta.json.bind-tck-3.0.0.jar");
    private static final String INVOCATION_END = "--invocation-end--";
    private static final String FAKE_MAVEN = """
            #!/bin/sh
            printf '<%s>\\n' "$@" >> "$MAVEN_ARGS_LOG"
            printf '%s\\n' '--invocation-end--' >> "$MAVEN_ARGS_LOG"
            """;

    @TempDir
    Path work;

    @Test
    void theJsonpInstallAndBothRunsUseARepositoryPrivateToTheCheckout() throws Exception {
        List<String> log = run(JSONP_SCRIPT, Map.of());

        // The install, then the api and the pluggability suites.
        assertEquals(3, occurrences(log, INVOCATION_END), String.join("\n", log));
        assertEquals(3, occurrences(log, "<-Dmaven.repo.local=" + work.resolve("checkout/.tck-repository") + ">"),
                String.join("\n", log));
        assertEquals(3, occurrences(log, sharedRepository()), String.join("\n", log));
    }

    @Test
    void theJsonbInstallAndRunUseARepositoryPrivateToTheCheckout() throws Exception {
        List<String> log = run(JSONB_SCRIPT, Map.of());

        assertEquals(2, occurrences(log, INVOCATION_END), String.join("\n", log));
        assertEquals(2, occurrences(log, "<-Dmaven.repo.local=" + work.resolve("checkout/.tck-repository") + ">"),
                String.join("\n", log));
        assertEquals(2, occurrences(log, sharedRepository()), String.join("\n", log));
    }

    @Test
    void theEnvironmentCanMoveThePrivateRepository() throws Exception {
        Path elsewhere = work.resolve("elsewhere");

        List<String> log = run(JSONB_SCRIPT, Map.of("TCK_LOCAL_REPOSITORY", elsewhere.toString()));

        assertEquals(2, occurrences(log, "<-Dmaven.repo.local=" + elsewhere + ">"), String.join("\n", log));
    }

    @Test
    void aTckInstalledInThePrivateRepositoryIsFound() throws Exception {
        Path elsewhere = work.resolve("elsewhere");

        List<String> log = run(JSONB_SCRIPT, Map.of("TCK_LOCAL_REPOSITORY", elsewhere.toString()), elsewhere);

        assertEquals(2, occurrences(log, INVOCATION_END), String.join("\n", log));
    }

    @Test
    void theTckArtifactsAreInstalledIntoTheRepositoryTheRunScriptsRead() throws Exception {
        List<String> log = install(Map.of(), false);

        // Four JSON-P artifacts (the aggregator POM among them), one JSON-B artifact.
        assertEquals(5, occurrences(log, INVOCATION_END), String.join("\n", log));
        assertEquals(5, occurrences(log, "<-Dmaven.repo.local=" + work.resolve("checkout/.tck-repository") + ">"),
                String.join("\n", log));
        assertEquals(5, occurrences(log, sharedRepository()), String.join("\n", log));
    }

    @Test
    void theEnvironmentMovesTheRepositoryTheTckIsInstalledInto() throws Exception {
        Path elsewhere = work.resolve("elsewhere");

        List<String> log = install(Map.of("TCK_LOCAL_REPOSITORY", elsewhere.toString()), false);

        assertEquals(5, occurrences(log, "<-Dmaven.repo.local=" + elsewhere + ">"), String.join("\n", log));
    }

    @Test
    void aTckAlreadyInTheSharedRepositoryIsNotInstalledAgain() throws Exception {
        List<String> log = install(Map.of(), true);

        assertEquals(List.of(), log);
    }

    private String sharedRepository() {
        return "<-Dmaven.repo.local.tail=" + work.resolve("home/.m2/repository") + ">";
    }

    private List<String> run(String scriptName, Map<String, String> environment)
            throws IOException, InterruptedException {
        return run(scriptName, environment, work.resolve("home/.m2/repository"));
    }

    /** Runs a copy of the script, with placeholders of the two TCK jars in that repository. */
    private List<String> run(String scriptName, Map<String, String> environment, Path tckRepository)
            throws IOException, InterruptedException {
        Path checkout = Files.createDirectories(work.resolve("checkout"));
        Path script = Files.copy(projectRoot(scriptName).resolve(scriptName), checkout.resolve(scriptName));
        Path home = Files.createDirectories(work.resolve("home"));
        for (String tckJar : TCK_JARS) {
            Path jar = tckRepository.resolve(tckJar.substring(".m2/repository/".length()));
            Files.createDirectories(jar.getParent());
            Files.writeString(jar, "jar", StandardCharsets.UTF_8);
        }
        Path bin = Files.createDirectories(work.resolve("bin"));
        for (Path maven : List.of(checkout.resolve("mvnw"), bin.resolve("mvn"))) {
            Files.writeString(maven, FAKE_MAVEN, StandardCharsets.UTF_8);
            assertTrue(maven.toFile().setExecutable(true));
        }
        Path argumentLog = work.resolve("maven-args.log");

        ProcessBuilder builder = new ProcessBuilder("/bin/bash", script.toString()).directory(work.toFile())
                .redirectErrorStream(true);
        builder.environment().remove("TCK_LOCAL_REPOSITORY");
        builder.environment().put("HOME", home.toString());
        builder.environment().put("PATH", bin + File.pathSeparator + System.getenv("PATH"));
        builder.environment().put("MAVEN_ARGS_LOG", argumentLog.toString());
        builder.environment().putAll(environment);
        Process process = builder.start();
        String output;
        try (var in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(0, process.waitFor(), output);
        return Files.readAllLines(argumentLog);
    }

    /**
     * Runs a copy of install-tck.sh on two fake bundles served from file:// URLs, with their SHA-256; with
     * {@code alreadyShared}, {@code HOME} holds placeholders of the two TCK jars an older install put there.
     */
    private List<String> install(Map<String, String> environment, boolean alreadyShared)
            throws IOException, InterruptedException, NoSuchAlgorithmException {
        Path bundles = Files.createDirectories(work.resolve("bundles"));
        Map<String, String> bundleEnvironment = new HashMap<>();
        bundle(bundles.resolve("jsonp.zip"), "jsonp-tck/artifacts/", List.of("jakarta.json-tck-common-2.1.1",
                "jakarta.json-tck-tests-2.1.1", "jakarta.json-tck-tests-pluggability-2.1.1",
                "jakarta.json-tck-2.1.1"), "JSONP", bundleEnvironment);
        bundle(bundles.resolve("jsonb.zip"), "jsonb-tck/artifacts/", List.of("jakarta.json.bind-tck-3.0.0"),
                "JSONB", bundleEnvironment);
        Path argumentLog = work.resolve("maven-args.log");
        Files.writeString(argumentLog, "", StandardCharsets.UTF_8);
        Path checkout = Files.createDirectories(work.resolve("checkout"));
        Path script = Files.copy(projectRoot(INSTALL_SCRIPT).resolve(INSTALL_SCRIPT), checkout.resolve(INSTALL_SCRIPT));
        Path home = Files.createDirectories(work.resolve("home"));
        if (alreadyShared) {
            for (String tckJar : TCK_JARS) {
                Path jar = home.resolve(tckJar);
                Files.createDirectories(jar.getParent());
                Files.writeString(jar, "jar", StandardCharsets.UTF_8);
            }
        }
        Path bin = Files.createDirectories(work.resolve("bin"));
        Path maven = bin.resolve("mvn");
        Files.writeString(maven, FAKE_MAVEN, StandardCharsets.UTF_8);
        assertTrue(maven.toFile().setExecutable(true));

        ProcessBuilder builder = new ProcessBuilder("/bin/bash", script.toString()).directory(work.toFile())
                .redirectErrorStream(true);
        builder.environment().remove("TCK_LOCAL_REPOSITORY");
        builder.environment().put("HOME", home.toString());
        builder.environment().put("PATH", bin + File.pathSeparator + System.getenv("PATH"));
        builder.environment().put("MAVEN_ARGS_LOG", argumentLog.toString());
        builder.environment().putAll(bundleEnvironment);
        builder.environment().putAll(environment);
        Process process = builder.start();
        String output;
        try (var in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(0, process.waitFor(), output);
        return Files.readAllLines(argumentLog);
    }

    /** A zip holding a placeholder jar and POM per artifact, and the URL and SHA-256 variables that name it. */
    private static void bundle(Path zip, String folder, List<String> artifacts, String prefix,
            Map<String, String> environment) throws IOException, NoSuchAlgorithmException {
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (String artifact : artifacts) {
                for (String extension : List.of(".jar", ".pom")) {
                    out.putNextEntry(new ZipEntry(folder + artifact + extension));
                    out.write(artifact.getBytes(StandardCharsets.UTF_8));
                    out.closeEntry();
                }
            }
        }
        environment.put(prefix + "_URL", zip.toUri().toString());
        environment.put(prefix + "_SHA256",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(zip))));
    }

    private static long occurrences(List<String> log, String line) {
        return log.stream().filter(line::equals).count();
    }

    /** The Champollion folder, found upwards from the working directory of the tests. */
    private static Path projectRoot(String scriptName) throws IOException {
        Path userDirectory = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path candidate = userDirectory; candidate != null; candidate = candidate.getParent()) {
            if (Files.isRegularFile(candidate.resolve(scriptName))) {
                return candidate;
            }
        }
        throw new IOException("Cannot locate " + scriptName + " from " + userDirectory);
    }
}
