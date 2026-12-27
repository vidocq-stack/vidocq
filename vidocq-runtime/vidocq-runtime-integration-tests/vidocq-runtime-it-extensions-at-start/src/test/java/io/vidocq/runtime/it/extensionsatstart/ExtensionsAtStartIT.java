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
package io.vidocq.runtime.it.extensionsatstart;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The build compatible extensions that run again at each start of a packaged application that has every brick with
 * one (Vidocq/vidocq#763): {@code vidocq:generate} froze them, the start loads the record, and the two that leave
 * work for the start, because the specification lets a configuration value decide what only an extension can decide,
 * run alone. Those are Cyrano's, which reads {@code <interface>/mp-rest/scope}, and Heisenberg's
 * {@code InterceptorPriorityExtension}, which reads {@code mp.fault.tolerance.interceptor.priority}.
 *
 * <p>The test names them. An extension that starts to ask {@code ExtensionPhase.isBuildTime()} makes the start run it
 * again, and a start that no longer loads everything from the record is paid by every application that has the
 * brick: that needs a decision, so the set changes in this test on purpose and not by accident.
 *
 * <p>The application has Cassini, Ravel, Cervantes, Cyrano, Heisenberg, Dirac, Grimm, Humboldt, Mansart (pool, data
 * and transactions), Noether and, with Foy, Kerckhoffs: every brick with a build compatible extension that the
 * runtime assembles. Knock has none, and Champollion's, Foy's and Vauban's come with the bricks above. Cassini serves
 * the REST resource as a Servlet of the Foy deployment, which is also where Kerckhoffs authenticates; Cervantes
 * protects the resource itself.
 */
class ExtensionsAtStartIT {

    /** The last line of a boot. */
    private static final String STARTED = "Vidocq - Started in";

    /** The detailed startup report, which has the {@code cdi extensions} row. */
    private static final String REPORT = "-Dvidocq.startup.report=detailed";

    /**
     * A start that runs an extension without the record of the build fails and says which classes differ; one that
     * runs an extension because it asked does not: the record was used.
     */
    private static final String ON_THE_RECORD = REPORT + " -Dvidocq.startup.require-frozen-extensions=true";

    /** What Vauban prints when the container generates a class at run time instead of at build. */
    private static final String RUNTIME_GENERATION = "RUNTIME CODE GENERATION FALLBACK";

    /** The prefix of the anomalies of a start that misses what the build step did. */
    private static final String GENERATE_ANOMALY = "[VIDOCQ-GEN-";

    /**
     * The {@code cdi extensions} row of the detailed report, its value to the end of the line, and the lines the
     * report wraps it on: they are indented under the value.
     */
    private static final Pattern CDI_EXTENSIONS = Pattern
            .compile("^\\s*cdi extensions\\s+(.+(?:\\R {10,}\\S.*)*)$", Pattern.MULTILINE);

    /** {@code 15 extensions frozen at build, 2 run at start: A, B}. */
    private static final Pattern FROZEN_AND_RAN = Pattern
            .compile("(\\d+) extensions? frozen at build, (\\d+) run at start: (.+)");

    /** {@code vidocq.resources.unbound=null}: an unbound {@code @Resource} name injects null instead of failing. */
    private static final String NULL_UNBOUND = " -Dvidocq.resources.unbound=null";

    /** The line Chappe logs once the default listener listens, with the port it bound. */
    private static final Pattern LISTENING = Pattern
            .compile("Chappe listener 'default' started on http://[^/]+:(\\d+)/");

    /** How long a packaged application may take to print the last line of its boot, or to refuse to start. */
    private static final Duration START_TIMEOUT = Duration.ofMinutes(1);

    /** What {@code vidocq:generate} writes of the build compatible extensions it ran (Vidocq/vauban#288). */
    private static final String FROZEN_RECORD = "META-INF/vauban-frozen-extensions.properties";

    /** What the application must name as run at start: the bricks whose specification lets the start decide. */
    private static final Set<String> RAN_AT_START = Set.of("CyranoRestClientCdiExtension",
            "InterceptorPriorityExtension");

    /** How many build compatible extensions the bricks of the application bring, at least, the two above included. */
    private static final int EXTENSIONS_OF_THE_BRICKS = 18;

    @Test
    void onlyTheExtensionsThatNeedTheStartRunAtStart(@TempDir Path dir) throws Exception {
        Path key = publicKey(dir);
        Launch launch = launch(distribution(), key, ON_THE_RECORD + NULL_UNBOUND);
        try {
            String boot = launch.untilStarted();
            Files.writeString(logs().resolve("extensions-at-start-run.log"), boot);
            assertTrue(boot.contains(STARTED), "the application did not start under "
                    + "require-frozen-extensions=true, which an extension that asked never fails:\n" + boot);

            Matcher row = CDI_EXTENSIONS.matcher(boot);
            assertTrue(row.find(), "the detailed report has no cdi extensions row:\n" + boot);
            String text = row.group(1).replaceAll("\\s+", " ").strip();
            Matcher counts = FROZEN_AND_RAN.matcher(text);
            assertTrue(counts.matches(), "some extensions are frozen at build and the others run at start, and the "
                    + "row says which: '" + text + "'\n" + boot);
            Set<String> ran = new TreeSet<>(Arrays.stream(counts.group(3).split(",")).map(String::strip).toList());
            assertEquals(new TreeSet<>(RAN_AT_START), ran, "the extensions that run at each start of the "
                    + "application changed: an extension that asks ExtensionPhase.isBuildTime() needs a decision, "
                    + "and so does one that stopped asking\n" + boot);
            assertEquals(RAN_AT_START.size(), Integer.parseInt(counts.group(2)), text);
            int frozen = Integer.parseInt(counts.group(1));
            assertTrue(frozen + RAN_AT_START.size() >= EXTENSIONS_OF_THE_BRICKS,
                    "the extensions of the bricks are frozen at build, all but the two above: " + text);
            assertFalse(boot.contains(RUNTIME_GENERATION), "the container generated classes at run time:\n" + boot);
            assertFalse(boot.contains(GENERATE_ANOMALY), "the start reports a build step it did not miss:\n" + boot);

            // The bricks are live, not only present: each answers over HTTP.
            Matcher port = LISTENING.matcher(boot);
            assertTrue(port.find(), "the application logged no listener:\n" + boot);
            String root = "http://127.0.0.1:" + port.group(1);
            assertEquals("200 pong done", get(root + "/api/ping", null), "Cassini, Ravel, Heisenberg, Dirac, Humboldt");
            assertEquals("401 ", get(root + "/api/ping/admin", null).substring(0, 4), "Cervantes: no token");
            assertEquals("401 ", get(root + "/whoami", null).substring(0, 4), "Kerckhoffs: no credentials");
            assertEquals("200 alice", get(root + "/whoami", "alice:wonderland"), "Kerckhoffs: BASIC");
            assertEquals("200 pooled", get(root + "/api/pool", null),
                    "vauban-resources: the @Resource field injected from the frozen record");
            assertEquals("200 null", get(root + "/api/pool/absent", null),
                    "vidocq.resources.unbound=null: the unbound name injects null");
        } finally {
            launch.stop();
        }
    }

    /**
     * The default {@code vidocq.resources.unbound=fail}: the same packaged application, whose {@code @Resource}
     * site names a name nothing binds, is refused at start, and the refusal names the site.
     */
    @Test
    void anUnboundNameFailsThePackagedStartByDefault(@TempDir Path dir) throws Exception {
        Launch launch = launch(distribution(), publicKey(dir), ON_THE_RECORD);
        try {
            String out = launch.untilEnd();
            Files.writeString(logs().resolve("extensions-at-start-unbound-fail.log"), out);
            assertTrue(launch.process.waitFor(30, TimeUnit.SECONDS), "the launch must end:\n" + out);
            assertNotEquals(0, launch.process.exitValue(), "the launch must fail:\n" + out);
            assertTrue(out.contains("@Resource names that do not resolve") && out.contains("java:comp/env/jdbc/absent"),
                    "the refusal names the unbound @Resource name:\n" + out);
            assertFalse(out.contains(STARTED), out);
        } finally {
            launch.stop();
        }
    }

    /**
     * {@code require-frozen-extensions=true} is what makes the start above a check: the same application without the
     * record {@code vidocq:generate} wrote runs every extension at start, and the start refuses it. Without that, the
     * start that runs the two askers would not tell a record that was used from one that was not.
     */
    @Test
    void withoutTheRecordTheSameStartIsRefused(@TempDir Path dir) throws Exception {
        Path copy = copy(distribution(), dir.resolve("dist"));
        Path jar = onlyJar(copy.resolve("app"), "vidocq-runtime-it-extensions-at-start-");
        try (FileSystem zip = FileSystems.newFileSystem(jar)) {
            Files.delete(zip.getPath(FROZEN_RECORD));
        }

        Launch launch = launch(copy, publicKey(dir), ON_THE_RECORD + NULL_UNBOUND);
        try {
            String out = launch.untilEnd();
            Files.writeString(logs().resolve("extensions-at-start-no-record.log"), out);
            assertTrue(launch.process.waitFor(30, TimeUnit.SECONDS), "the launch must end:\n" + out);
            assertNotEquals(0, launch.process.exitValue(), "the launch must fail:\n" + out);
            assertTrue(out.contains(GENERATE_ANOMALY.concat("003]")) && out.contains("require-frozen-extensions is true"),
                    "the start is refused for the missing record:\n" + out);
            assertFalse(out.contains(STARTED), out);
        } finally {
            launch.stop();
        }
    }

    /** The distribution {@code vidocq:package} wrote. */
    private static Path distribution() {
        Path distribution = Path.of(System.getProperty("it.distribution"));
        assertTrue(Files.isRegularFile(launcher(distribution)), "vidocq:package wrote no launcher: "
                + launcher(distribution));
        return distribution;
    }

    private static Path launcher(Path distribution) {
        return distribution.resolve("bin").resolve(System.getProperty("it.launcher"));
    }

    /** A verification key for MicroProfile JWT: Cervantes' start check reads it, the test sends no token. */
    private static Path publicKey(Path dir) throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        return Files.writeString(dir.resolve("key.pem"), "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(keys.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n");
    }

    private static Path logs() throws IOException {
        return Files.createDirectories(Path.of(System.getProperty("it.logs")));
    }

    /** The launch of what the build packaged, with the given {@code JDK_JAVA_OPTIONS}. */
    private static Launch launch(Path distribution, Path key, String options) throws IOException {
        ProcessBuilder command = new ProcessBuilder(launcher(distribution).toString()).redirectErrorStream(true);
        command.environment().put("JAVA_HOME", System.getProperty("java.home"));
        command.environment().put("JDK_JAVA_OPTIONS", options);
        command.environment().remove("JAVA_OPTS");
        command.environment().put("MP_JWT_VERIFY_PUBLICKEY_LOCATION", key.toUri().toString());
        return new Launch(command.start());
    }

    /**
     * {@code <status> <body>} of a GET, with the BASIC credentials {@code user:password} when given.
     */
    private static String get(String url, String credentials) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30));
        if (credentials != null) {
            request.header("Authorization", "Basic "
                    + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return response.statusCode() + " " + response.body();
        }
    }

    private static Path copy(Path from, Path to) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path file : files.toList()) {
                Path target = to.resolve(from.relativize(file).toString());
                if (Files.isDirectory(file)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
        return to;
    }

    private static Path onlyJar(Path dir, String prefix) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> jars = files.filter(file -> file.getFileName().toString().startsWith(prefix)).toList();
            assertEquals(1, jars.size(), () -> "one jar " + prefix + "* expected in " + dir + ": " + jars);
            return jars.getFirst();
        }
    }

    /** The application process, read until its boot ends. */
    private record Launch(Process process) {

        /** What the application prints up to the last line of its boot, or up to its end when it does not start. */
        String untilStarted() throws Exception {
            return read(true);
        }

        /** What the application prints until it ends: a start that is refused. */
        String untilEnd() throws Exception {
            return read(false);
        }

        private String read(boolean stopAtStarted) throws Exception {
            try (ExecutorService reader = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<String> read = reader.submit(() -> {
                    StringBuilder out = new StringBuilder();
                    try (BufferedReader lines = process.inputReader(StandardCharsets.UTF_8)) {
                        String line;
                        while ((line = lines.readLine()) != null) {
                            out.append(line).append('\n');
                            if (stopAtStarted && line.contains(STARTED)) {
                                break;
                            }
                        }
                    }
                    return out.toString();
                });
                try {
                    return read.get(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    throw new AssertionError("the application did not boot within " + START_TIMEOUT, e);
                }
            }
        }

        /** Stops the processes the launcher started, then the launcher: none outlives the test, holding its port. */
        void stop() throws InterruptedException {
            List<ProcessHandle> children = process.descendants().toList();
            children.forEach(ProcessHandle::destroy);
            for (ProcessHandle child : children) {
                try {
                    child.onExit().get(30, TimeUnit.SECONDS);
                } catch (ExecutionException | TimeoutException e) {
                    child.destroyForcibly();
                    fail("the launcher left a process running after it was stopped: " + child.pid(), e);
                }
            }
            process.destroy();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        }
    }
}
