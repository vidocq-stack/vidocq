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
package io.vidocq.runtime.maven.dev;

import io.vidocq.runtime.devservices.host.DevServicesFlag;
import io.vidocq.runtime.devservices.host.SecretMasking;
import io.vidocq.runtime.devservices.host.TestReports;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * One Surefire run as a subprocess (spec §2.3): {@code mvn process-test-classes surefire:test}, offline and quiet,
 * so the tests run exactly as {@code mvn test} runs them — the same module path, {@code argLine} and JUnit launcher
 * listeners, and the runtime dependencies {@code vidocq:test-path} names at {@code process-test-classes} for the
 * application {@code @VidocqIntegrationTest} starts (BUG-20261030-06). Its output goes to the log file, overwritten per run; the stale {@code TEST-*.xml} are deleted first,
 * so that the reports found afterwards are this run's. The command line holds no secret of the dev services: their
 * passwords, and the URLs that hold credentials, go to a properties file of the build directory, created
 * {@code rw-------} where the file system has POSIX permissions and deleted once the run ended, and the command line
 * names that file the way {@link SecretsRoute} says; on the command line, any local user would read them with
 * {@code ps} (BUG-20261219-42). A Maven killed outright leaves the file there. The command line is still never
 * logged. Surefire copies every system property of the test JVM, the secrets among them, into the reports it writes
 * with the default permissions of new files: a run with secrets first makes the directory of the reports
 * {@code rwx------}, and every run asks Surefire for reports without their {@code <properties>}, which it still
 * writes for a test that fails (BUG-20261219-54).
 *
 * <p>A run that misses an artifact offline runs again online, once, with the same tests: {@code vidocq:dev} resolves
 * only the runtime dependencies, so on a new project, or after a test dependency was added, the test-scope jars and
 * Surefire's JUnit provider may never have been downloaded (BUG-20261106-01). The log is then the online run's.
 *
 * <p>A run builds the outputs {@link TestOutputs} names, and no other: under {@code vidocq:dev} the main output is
 * the recompile's (BUG-20261117-01).
 */
final class TestRunner implements ContinuousTesting.Launcher {

    /** How long a cancelled run may take to stop before it is killed. */
    static final Duration GRACE = Duration.ofSeconds(10);

    private final Path projectDir;
    private final String maven;
    private final TestServices services;
    private final Path logFile;
    private final Path reportsDir;
    private final TestOutputs outputs;
    private final List<SavedWhileCompiling> saved;

    /**
     * @param maven    the Maven executable, as {@link RecompileRunner#detectMavenExecutable} finds it
     * @param services the dev services of the runs, whose keys each run gets as {@code -D}, in their order
     * @param outputs  the outputs the runs build
     * @param saved    what tells each run the saves the previous one missed, as {@code outputs} gives it
     */
    TestRunner(Path projectDir, String maven, TestServices services, Path logFile, Path reportsDir,
            TestOutputs outputs, List<SavedWhileCompiling> saved) {
        this.projectDir = projectDir;
        this.maven = maven;
        this.services = services;
        this.logFile = logFile;
        this.reportsDir = reportsDir;
        this.outputs = outputs;
        this.saved = List.copyOf(saved);
    }

    /**
     * The command (spec §2.3), offline ({@code -o}) unless it runs again after an offline miss. It carries the
     * switches of {@code outputs}: under {@code vidocq:dev} a run leaves the main output to the recompile
     * (BUG-20261117-01). {@code vidocq.dev.devServices=false} comes last and a key of that name in
     * {@code properties} is dropped: the test JVM never starts containers of its own, since the plugin JVM hosts
     * them, once for every run (BUG-20261114-08). The {@link #secrets} of {@code properties} stay off it:
     * {@code secretsOption}, which names the file that holds them, follows the others, when there is one.
     */
    static List<String> command(String maven, TestOutputs outputs, List<String> tests,
            Map<String, String> properties, String secretsOption, boolean offline) {
        List<String> cmd = new ArrayList<>(List.of(maven, "-ntp"));
        if (offline) {
            cmd.add("-o");
        }
        cmd.addAll(List.of("-q", "process-test-classes", "surefire:test",
                "-DfailIfNoTests=false", "-Dsurefire.failIfNoSpecifiedTests=false", "-DenablePropertiesElement=false"));
        cmd.addAll(outputs.skips());
        if (!tests.isEmpty()) {
            cmd.add("-Dtest=" + String.join(",", tests));
        }
        properties.forEach((key, value) -> {
            if (!DevServicesFlag.KEY.equals(key) && !SecretMasking.holdsSecret(key, value)) {
                cmd.add("-D" + key + "=" + value);
            }
        });
        if (secretsOption != null) {
            cmd.add(secretsOption);
        }
        cmd.add("-D" + DevServicesFlag.KEY + "=false");
        return cmd;
    }

    /** The keys of {@code properties} that name a secret, or whose value holds credentials, in their order. */
    static Map<String, String> secrets(Map<String, String> properties) {
        Map<String, String> secrets = new LinkedHashMap<>();
        properties.forEach((key, value) -> {
            if (SecretMasking.holdsSecret(key, value)) {
                secrets.put(key, value);
            }
        });
        return secrets;
    }

    /** Readies the dev services of the run: under {@code vidocq:dev}, the tests' own, at the first run. */
    @Override
    public void prepare() {
        services.prepare();
    }

    /**
     * The run gets the keys of its dev services as they are when it starts. Before its Maven starts, a source saved
     * while the previous run compiled it loses the class that run left, so that this run compiles it; when the run
     * ends, the classes it leaves are noted for the next one (BUG-20261117-03). Its secrets go to a file next to the
     * log, which the run's processes share and which is deleted once it ended.
     */
    @Override
    public ContinuousTesting.Launched launch(List<String> tests) throws IOException {
        deleteReports(reportsDir);
        Path buildDir = Files.createDirectories(logFile.toAbsolutePath().getParent());
        Map<String, String> keys = services.keys();
        Map<String, String> secrets = secrets(keys);
        if (!secrets.isEmpty()) {
            TestReports.restrict(Files.createDirectories(reportsDir));
        }
        Path secretsFile = secrets.isEmpty() ? null : OwnerOnlyFile.properties(buildDir, secrets);
        String option = secretsFile == null ? null : services.secretsRoute().option(secretsFile);
        if (secretsFile != null) {
            services.secretsRoute().used();
        }
        saved.forEach(SavedWhileCompiling::compileStarts);
        Process offline;
        try {
            offline = start(command(maven, outputs, tests, keys, option, true));
        } catch (IOException | RuntimeException e) {
            OwnerOnlyFile.delete(secretsFile);
            throw e;
        }
        return new Running(offline, logFile, () -> start(command(maven, outputs, tests, keys, option, false)),
                () -> {
                    OwnerOnlyFile.delete(secretsFile);
                    saved.forEach(SavedWhileCompiling::compileEnds);
                });
    }

    /** Deletes what the run that started at {@code since} wrote in the outputs the runs build, once it was stopped. */
    @Override
    public void discard(Instant since) throws IOException {
        outputs.discard(since);
    }

    /** Stops the dev services of the runs, once the last run ended. */
    @Override
    public void close() {
        services.close();
    }

    /** Starts {@code command} in the project, its output overwriting the log. */
    private Process start(List<String> command) throws IOException {
        return new ProcessBuilder(command)
                .directory(projectDir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(logFile.toFile())
                .start();
    }

    /**
     * Whether the log of a run shows Maven missing an artifact it may not download offline, in either of the ways
     * Maven says it, as opposed to any other failure (BUG-20261106-01). {@code false} when the log cannot be read.
     */
    static boolean missedOffline(Path logFile) {
        try {
            String log = Files.readString(logFile, StandardCharsets.UTF_8);
            return log.contains(" in offline mode and the artifact ") || log.contains("repository system is offline");
        } catch (IOException | UncheckedIOException _) {
            return false;
        }
    }

    /**
     * Whether the log of a run shows a compiler failure — Maven's {@code COMPILATION ERROR} block, or a
     * {@code Compilation failure} of the compiler plugin — as opposed to any other failure before the tests, such as
     * a Surefire provider missing offline (#138). {@code false} when the log cannot be read.
     */
    static boolean compilationFailed(Path logFile) {
        try {
            String log = Files.readString(logFile, StandardCharsets.UTF_8);
            return log.contains("COMPILATION ERROR") || log.contains("Compilation failure");
        } catch (IOException | UncheckedIOException _) {
            return false;
        }
    }

    /** Deletes the {@code TEST-*.xml} of {@code dir}, and nothing else. */
    static void deleteReports(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> listing = Files.list(dir)) {
            for (Path report : listing.filter(SurefireReports::isReport).toList()) {
                Files.deleteIfExists(report);
            }
        }
    }

    /**
     * Destroys {@code root} and every process it started (spec §2.3). The descendants are listed first, while they
     * are still attached to it, then each gets a {@code SIGTERM}. Only {@code root}, which this JVM started and
     * reaps, is waited for, {@code grace} at most. Whatever is still alive afterwards gets a {@code SIGKILL} at once:
     * a descendant that ignores {@code SIGTERM}, or a zombie that a container's PID 1 never reaps, must not hold up
     * the reload loop for the whole grace period (#138).
     */
    static void destroyTree(ProcessHandle root, Duration grace) {
        List<ProcessHandle> descendants = root.descendants().toList();
        descendants.forEach(ProcessHandle::destroy);
        root.destroy();
        try {
            root.onExit().get(grace.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException _) {
            // killed below
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        if (root.isAlive()) {
            root.destroyForcibly();
        }
        descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
    }

    /** Starts the online run of a run that missed an artifact offline. */
    @FunctionalInterface
    private interface OnlineRun {
        Process start() throws IOException;
    }

    /**
     * The offline run, then the online one when the offline run missed an artifact. Until {@link #waitFor} has taken
     * that decision, the run has not ended: a cancel that comes after the offline process exited, but before the
     * online one starts, stops the run, and no online run starts.
     */
    private static final class Running implements ContinuousTesting.Launched {

        private final Object lock = new Object();
        private final Path logFile;
        /** What to do once the run ended, on the thread that waited for it. */
        private final Runnable onEnd;
        /** Guarded by lock. */
        private Process process;
        /** Guarded by lock: the online run still to start after an offline miss, {@code null} once decided. */
        private OnlineRun online;
        /** Guarded by lock. */
        private boolean cancelled;

        Running(Process offline, Path logFile, OnlineRun online, Runnable onEnd) {
            this.process = offline;
            this.logFile = logFile;
            this.online = online;
            this.onEnd = onEnd;
        }

        /** A wait that is interrupted says nothing of the end of the run: {@code onEnd} does not run. */
        @Override
        public int waitFor() throws InterruptedException {
            int exit = waitForItsProcesses();
            onEnd.run();
            return exit;
        }

        private int waitForItsProcesses() throws InterruptedException {
            Process first;
            synchronized (lock) {
                first = process;
            }
            int exit = first.waitFor();
            Process again;
            synchronized (lock) {
                OnlineRun start = !cancelled && runsAgain(first) ? online : null;
                online = null;
                if (start == null) {
                    return exit;
                }
                try {
                    process = start.start();
                } catch (IOException _) {
                    return exit;
                }
                again = process;
            }
            return again.waitFor();
        }

        /** Guarded by lock: whether {@code ended}, the offline process, missed an artifact and runs again online. */
        private boolean runsAgain(Process ended) {
            return online != null && ended.exitValue() != 0 && missedOffline(logFile);
        }

        @Override
        public void cancel() {
            Process stopping;
            synchronized (lock) {
                stopping = process;
                if (!stopping.isAlive() && !runsAgain(stopping)) {
                    return;
                }
                cancelled = true;
            }
            destroyTree(stopping.toHandle(), GRACE);
        }

        @Override
        public boolean cancelled() {
            synchronized (lock) {
                return cancelled;
            }
        }
    }
}
