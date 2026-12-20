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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestRunnerTest {

    private static final Duration PID_TIMEOUT = Duration.ofSeconds(20);

    /** The runs of a session without dev services. */
    private static final TestServices NO_KEYS = TestServices.fixed(Map.of());

    /** The outputs of {@code vidocq:test}, whose runs build the main output too. */
    private static final TestOutputs BOTH = TestOutputs.ofVidocqTest(
            new TestOutputs.Output(Path.of("target/classes"), List.of()),
            new TestOutputs.Output(Path.of("target/test-classes"), List.of()));

    @Test
    void allTestsRunWithoutDevServicesOfTheirOwn() {
        assertEquals(List.of("mvn", "-ntp", "-o", "-q", "process-test-classes", "surefire:test",
                        "-DfailIfNoTests=false", "-Dsurefire.failIfNoSpecifiedTests=false",
                        "-DenablePropertiesElement=false",
                        "-Dvidocq.dev.devServices=false"),
                TestRunner.command("mvn", BOTH, List.of(), Map.of(), null, true));
    }

    /**
     * BUG-20261117-01: under {@code vidocq:dev} the recompile of the dev loop builds the main output. A run compiles
     * no main source, copies no main resource and generates nothing: started just after a save, it compiled the main
     * sources itself, the change stopped it while javac wrote, and the recompile then found every class newer than its
     * source and failed on the classes javac had not written.
     */
    @Test
    void underVidocqDevARunLeavesTheMainOutputToTheRecompile() {
        assertEquals(List.of("mvn", "-ntp", "-o", "-q", "process-test-classes", "surefire:test",
                        "-DfailIfNoTests=false", "-Dsurefire.failIfNoSpecifiedTests=false",
                        "-DenablePropertiesElement=false",
                        "-Dmaven.main.skip=true", "-Dmaven.resources.skip=true", "-Dvidocq.generate.skip=true",
                        "-Dtest=com.acme.ATest#x", "-Dvidocq.dev.devServices=false"),
                TestRunner.command("mvn",
                        TestOutputs.ofVidocqDev(new TestOutputs.Output(Path.of("target/test-classes"), List.of())),
                        List.of("com.acme.ATest#x"), Map.of(), null, true));
    }

    /** BUG-20261117-01: a run that was stopped loses what it wrote in the outputs its runner builds. */
    @Test
    void aStoppedRunIsDiscardedFromTheOutputsOfItsRunner(@TempDir Path dir) throws Exception {
        Path testClasses = Files.createDirectories(dir.resolve("target/test-classes"));
        Path halfBuilt = Files.writeString(testClasses.resolve("ATest.class"), "half");
        TestRunner runner = new TestRunner(dir, "mvn", NO_KEYS, dir.resolve("target/t.log"),
                dir.resolve("target/surefire-reports"),
                TestOutputs.ofVidocqDev(new TestOutputs.Output(testClasses, List.of())), List.of());

        runner.discard(Files.getLastModifiedTime(halfBuilt).toInstant());

        assertFalse(Files.exists(halfBuilt), "what the stopped run wrote");
    }

    /**
     * BUG-20261117-03: a test source saved while a run compiles it, after javac read it, is compiled by the next run.
     * The run ended before the dev loop heard of the save, so nothing stopped it. The Maven of this test is the
     * compiler plugin and its javac in short: its first run writes the class after the source was saved again, and
     * every run notes whether it found that class when it started.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aSaveMadeWhileARunCompilesIsCompiledByTheNextRun(@TempDir Path dir) throws Exception {
        Path testSources = dir.resolve("src/test/java");
        Files.createDirectories(testSources.resolve("acme"));
        Path source = Files.writeString(testSources.resolve("acme/MenuTest.java"), "class MenuTest { }\n");
        // Saved a minute ago: the save the first run makes shows on a file system that keeps the time to the second.
        Files.setLastModifiedTime(source, FileTime.from(Instant.now().minusSeconds(60)));
        TestOutputs outputs =
                TestOutputs.ofVidocqDev(new TestOutputs.Output(dir.resolve("target/test-classes"), List.of(testSources)));
        List<String> info = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        TestRunner runner = new TestRunner(dir, script(dir, """
                if [ -e target/test-classes/acme/MenuTest.class ]; then echo "its class is there"; else echo "no class"; fi >> runs.txt
                if [ ! -e compiled-once ]; then
                  echo "// saved again, after javac read the source" >> src/test/java/acme/MenuTest.java
                  mkdir -p target/test-classes/acme
                  echo "the class of what javac read" > target/test-classes/acme/MenuTest.class
                  touch compiled-once
                fi
                """).toString(), NO_KEYS, dir.resolve("target/t.log"), dir.resolve("target/surefire-reports"), outputs,
                outputs.savedWhileCompiling(info::add, warnings::add));

        assertEquals(0, runner.launch(List.of()).waitFor());
        assertEquals(0, runner.launch(List.of()).waitFor());

        assertEquals(List.of("no class", "no class"), Files.readAllLines(dir.resolve("runs.txt")),
                "what each run found: the second one compiles the source, as it has no class");
        assertEquals(List.of("Tests: MenuTest.java was saved since the previous run started and its class is not"
                + " older: compiling it again."), info);
        assertEquals(List.of(), warnings);
    }

    /** BUG-20261106-01: the run again after an offline miss goes online, its command otherwise the same. */
    @Test
    void anOnlineRunHasNoOfflineSwitch() {
        assertEquals(List.of("mvn", "-ntp", "-q", "process-test-classes", "surefire:test",
                        "-DfailIfNoTests=false", "-Dsurefire.failIfNoSpecifiedTests=false",
                        "-DenablePropertiesElement=false",
                        "-Dvidocq.dev.devServices=false"),
                TestRunner.command("mvn", BOTH, List.of(), Map.of(), null, false));
    }

    @Test
    void aRerunNamesItsTestsAndTheDevKeysFollowInOrder() {
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("vidocq.pool.url", "jdbc:postgresql://localhost:5432/dev");
        keys.put("vidocq.dev.provided.vidocq.pool.url", "postgres");
        keys.put("vidocq.dev.devServices", "true");

        assertEquals(List.of("/w/mvnw", "-ntp", "-o", "-q", "process-test-classes", "surefire:test",
                        "-DfailIfNoTests=false", "-Dsurefire.failIfNoSpecifiedTests=false",
                        "-DenablePropertiesElement=false",
                        "-Dtest=com.acme.ATest#x,com.acme.BTest#y",
                        "-Dvidocq.pool.url=jdbc:postgresql://localhost:5432/dev",
                        "-Dvidocq.dev.provided.vidocq.pool.url=postgres",
                        "-Dvidocq.dev.devServices=false"),
                TestRunner.command("/w/mvnw", BOTH, List.of("com.acme.ATest#x", "com.acme.BTest#y"), keys, null,
                        true),
                "a switch among the keys never reaches the tests: the plugin hosts their containers");
    }

    /**
     * A password, or a URL that holds credentials, never goes on the command line of a run, which any local user reads
     * with {@code ps}: the option of the run's route names the file that holds them (BUG-20261219-42).
     */
    @Test
    void aSecretOfTheDevKeysStaysOffTheCommandLine() {
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("vidocq.pool.url", "jdbc:postgresql://localhost:5432/dev");
        keys.put("vidocq.pool.password", "s3cret");
        keys.put("vidocq.pool.other.url", "jdbc:postgresql://bob:hunter2@localhost:5432/dev");
        Path file = Path.of("target/secrets.properties");

        List<String> command = TestRunner.command("mvn", BOTH, List.of(), keys, SecretsRoute.LISTENER.option(file),
                true);

        assertEquals(List.of("mvn", "-ntp", "-o", "-q", "process-test-classes", "surefire:test",
                "-DfailIfNoTests=false", "-Dsurefire.failIfNoSpecifiedTests=false",
                "-DenablePropertiesElement=false",
                "-Dvidocq.pool.url=jdbc:postgresql://localhost:5432/dev",
                "-Dvidocq.dev.secrets-file=" + file.toAbsolutePath(),
                "-Dvidocq.dev.devServices=false"), command);
        assertEquals(Map.of("vidocq.pool.password", "s3cret",
                        "vidocq.pool.other.url", "jdbc:postgresql://bob:hunter2@localhost:5432/dev"),
                TestRunner.secrets(keys));
    }

    /** A fake Maven that shows the file an option of {@code property} names: its path, its permissions, its content. */
    private static Path showing(Path dir, String property) throws Exception {
        return script(dir, """
                for a in "$@"; do
                  case "$a" in
                    -D%s=*) f="${a#*=}"; echo "file: $f"; ls -l "$f"; cat "$f" ;;
                  esac
                done
                echo "args: $*"
                """.formatted(property));
    }

    /**
     * The run's Maven gets the path of a file only its owner reads, {@code vidocq-runtime-junit} reads the secrets
     * from it in the test JVM, and Surefire never sees them; the file is deleted once the run ended
     * (BUG-20261219-42).
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aRunHandsItsSecretsOverInAFileOnlyItsOwnerReads(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("target/vidocq-dev-tests.log");
        TestRunner runner = new TestRunner(dir, showing(dir, SecretsRoute.FILE_PROPERTY).toString(),
                TestServices.fixed(Map.of("vidocq.pool.password", "s3cret")), log,
                dir.resolve("target/surefire-reports"), BOTH, List.of());

        assertEquals(0, runner.launch(List.of()).waitFor());

        List<String> lines = Files.readAllLines(log);
        assertTrue(lines.contains("vidocq.pool.password=s3cret"), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("-rw-------")), lines.toString());
        String args = lines.stream().filter(l -> l.startsWith("args: ")).findFirst().orElseThrow();
        assertFalse(args.contains("s3cret"), args);
        assertFalse(args.contains(SecretsRoute.SUREFIRE_PROPERTY), args);
        Path file = Path.of(lines.stream().filter(l -> l.startsWith("file: ")).findFirst().orElseThrow()
                .substring("file: ".length()));
        assertFalse(Files.exists(file), "the file outlived the run");
    }

    /**
     * BUG-20261219-54: Surefire copies the system properties of the test JVM, the dev services' secrets among them,
     * into each {@code TEST-*.xml}, with the default permissions of new files. A run that hands secrets over closes the
     * directory of the reports to the other accounts before its Maven starts, creating it when there is none yet.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aRunWithSecretsClosesTheReportsToOtherAccounts(@TempDir Path dir) throws Exception {
        Path reports = dir.resolve("target/surefire-reports");
        Path log = dir.resolve("target/t.log");
        TestRunner runner = new TestRunner(dir, script(dir, "ls -ld target/surefire-reports\n").toString(),
                TestServices.fixed(Map.of("vidocq.pool.password", "s3cret")), log, reports, BOTH, List.of());

        assertEquals(0, runner.launch(List.of()).waitFor());

        assertTrue(Files.readString(log).startsWith("drwx------"), Files.readString(log));
    }

    /** A run without secrets leaves the reports as they are. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aRunWithoutSecretsLeavesTheReportsAlone(@TempDir Path dir) throws Exception {
        Path reports = Files.createDirectories(dir.resolve("target/surefire-reports"));
        Files.setPosixFilePermissions(reports, PosixFilePermissions.fromString("rwxr-xr-x"));
        TestRunner runner = new TestRunner(dir, script(dir, "exit 0\n").toString(),
                TestServices.fixed(Map.of("vidocq.pool.url", "jdbc:postgresql://localhost:5432/dev")),
                dir.resolve("target/t.log"), reports, BOTH, List.of());

        assertEquals(0, runner.launch(List.of()).waitFor());

        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(reports)));
    }

    /**
     * Without {@code vidocq-runtime-junit} in the tests, Surefire's {@code systemPropertiesFile} carries the secrets,
     * and the first run that hands some over says so, once.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void withoutTheListenerSurefireCarriesTheSecretsAndTheFirstRunSaysSo(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("target/vidocq-dev-tests.log");
        List<String> warnings = new ArrayList<>();
        TestRunner runner = new TestRunner(dir, showing(dir, SecretsRoute.SUREFIRE_PROPERTY).toString(),
                TestServices.routed(TestServices.fixed(Map.of("vidocq.pool.password", "s3cret")),
                        SecretsRoute.surefire(warnings::add)), log,
                dir.resolve("target/surefire-reports"), BOTH, List.of());

        assertEquals(0, runner.launch(List.of()).waitFor());
        assertEquals(0, runner.launch(List.of()).waitFor());

        assertTrue(Files.readAllLines(log).contains("vidocq.pool.password=s3cret"), Files.readString(log));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("through Surefire's systemPropertiesFile"), warnings.getFirst());
    }

    /** A Maven that cannot start leaves no file of secrets behind. */
    @Test
    void aRunThatCannotStartLeavesNoFileOfSecrets(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("target");
        TestRunner runner = new TestRunner(dir, dir.resolve("no-such-mvn").toString(),
                TestServices.fixed(Map.of("vidocq.pool.password", "s3cret")), target.resolve("t.log"),
                target.resolve("surefire-reports"), BOTH, List.of());

        assertThrows(IOException.class, () -> runner.launch(List.of()));

        try (var files = Files.list(target)) {
            assertEquals(List.of(), files.filter(f -> f.getFileName().toString().endsWith(".properties")).toList());
        }
    }

    /** {@code vidocq:test}'s keys, or none: there is nothing to ready, nothing to close, and they keep their order. */
    @Test
    void aFixedSetOfKeysNeedsNoReadying() {
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("vidocq.pool.url", "jdbc:postgresql://localhost:32790/vidocq");
        keys.put("vidocq.dev.provided.vidocq.pool.url", "postgres");
        TestServices services = TestServices.fixed(keys);
        keys.clear();

        services.prepare();
        services.close();

        assertEquals(List.of("vidocq.pool.url", "vidocq.dev.provided.vidocq.pool.url"),
                List.copyOf(services.keys().keySet()));
    }

    /**
     * BUG-20261114-08: under {@code vidocq:dev}, the tests' own dev services are readied before a run, and the run gets
     * their keys as they are when it starts; closing the runner closes them.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aRunGetsTheKeysOfTheServicesReadiedForIt(@TempDir Path dir) throws Exception {
        List<String> calls = new ArrayList<>();
        Map<String, String> keys = new LinkedHashMap<>();
        TestServices services = new TestServices() {
            @Override
            public void prepare() {
                calls.add("prepare");
                keys.put("vidocq.pool.url", "jdbc:postgresql://localhost:32790/vidocq");
            }

            @Override
            public Map<String, String> keys() {
                return Map.copyOf(keys);
            }

            @Override
            public void close() {
                calls.add("close");
            }
        };
        Path log = dir.resolve("target/vidocq-dev-tests.log");
        TestRunner runner = new TestRunner(dir, script(dir, "echo \"args: $*\"\n").toString(), services, log,
                dir.resolve("target/surefire-reports"), BOTH, List.of());

        runner.prepare();
        assertEquals(0, runner.launch(List.of()).waitFor());
        runner.close();

        assertTrue(Files.readString(log).contains(" -Dvidocq.pool.url=jdbc:postgresql://localhost:32790/vidocq"
                + " -Dvidocq.dev.devServices=false"), Files.readString(log));
        assertEquals(List.of("prepare", "close"), calls);
    }

    private static Path script(Path dir, String body) throws Exception {
        Path maven = dir.resolve("fake-mvn");
        Files.writeString(maven, "#!/bin/sh\n" + body);
        assertTrue(maven.toFile().setExecutable(true));
        return maven;
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aRunDeletesTheStaleReportsAndLogsItsOutput(@TempDir Path dir) throws Exception {
        Path reports = Files.createDirectories(dir.resolve("target/surefire-reports"));
        Files.writeString(reports.resolve("TEST-com.acme.Old.xml"), "<testsuite/>");
        Files.writeString(reports.resolve("notes.txt"), "kept");
        Path log = dir.resolve("target/vidocq-dev-tests.log");
        TestRunner runner = new TestRunner(dir, script(dir, "echo \"args: $*\"\n").toString(), NO_KEYS, log,
                reports, BOTH, List.of());

        assertEquals(0, runner.launch(List.of()).waitFor());

        assertFalse(Files.exists(reports.resolve("TEST-com.acme.Old.xml")), "a stale report");
        assertTrue(Files.exists(reports.resolve("notes.txt")), "only the reports are deleted");
        assertTrue(Files.readString(log).contains("args: -ntp -o -q process-test-classes surefire:test"),
                Files.readString(log));
    }

    /** What Maven 3.9 logs, offline, for a test dependency that was never downloaded (BUG-20261106-01). */
    private static final String OFFLINE_MISS = """
            [ERROR] Failed to execute goal on project todo: Could not resolve dependencies for project \
            com.acme:todo:jar:1.0.0-SNAPSHOT
            [ERROR] dependency: io.vidocq.runtime:vidocq-runtime-junit:jar:0.4.0-RC2 (test)
            [ERROR] \tCannot access central (https://repo.maven.apache.org/maven2) in offline mode and the artifact \
            io.vidocq.runtime:vidocq-runtime-junit:jar:0.4.0-RC2 has not been downloaded from it before.
            """;

    /** A fake Maven that misses an artifact offline and, online, logs its arguments in {@code online.txt}. */
    private static Path missingOffline(Path dir) throws Exception {
        Files.writeString(dir.resolve("offline-miss.txt"), OFFLINE_MISS);
        return script(dir, """
                case " $* " in
                  *" -o "*) cat offline-miss.txt; echo $$ > offline.pid; exit 1 ;;
                  *) echo "args: $*"; echo "args: $*" >> online.txt; exit 0 ;;
                esac
                """);
    }

    /**
     * BUG-20261106-01: the first run of a new project under {@code vidocq:dev} failed, offline, on the test
     * dependencies that {@code process-classes vidocq:dev} never resolves. A run that misses an artifact offline runs
     * again online, once, and the log is the online run's.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aRunThatMissesAnArtifactOfflineRunsAgainOnline(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("target/vidocq-dev-tests.log");
        TestRunner runner = new TestRunner(dir, missingOffline(dir).toString(), NO_KEYS, log,
                dir.resolve("target/surefire-reports"), BOTH, List.of());

        ContinuousTesting.Launched launched = runner.launch(List.of("com.acme.ATest#x"));

        assertEquals(0, launched.waitFor());
        assertFalse(launched.cancelled());
        assertEquals(List.of("args: -ntp -q process-test-classes surefire:test -DfailIfNoTests=false"
                        + " -Dsurefire.failIfNoSpecifiedTests=false -DenablePropertiesElement=false"
                        + " -Dtest=com.acme.ATest#x"
                        + " -Dvidocq.dev.devServices=false"),
                Files.readAllLines(dir.resolve("online.txt")), "one online run, the same tests");
        assertFalse(Files.readString(log).contains("offline mode"), Files.readString(log));
    }

    /** BUG-20261106-01: any other failure is the run's verdict, never a reason to run again. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aFailureThatIsNotAnOfflineMissDoesNotRunAgain(@TempDir Path dir) throws Exception {
        Path maven = script(dir, "echo \"args: $*\" >> calls.txt\necho '[ERROR] COMPILATION ERROR : '\nexit 1\n");
        TestRunner runner = new TestRunner(dir, maven.toString(), NO_KEYS, dir.resolve("target/t.log"),
                dir.resolve("target/surefire-reports"), BOTH, List.of());

        assertEquals(1, runner.launch(List.of()).waitFor());

        assertEquals(1, Files.readAllLines(dir.resolve("calls.txt")).size(), "a single run");
    }

    /**
     * BUG-20261106-01: a cancel that comes after the offline run missed an artifact, before the online run starts,
     * stops the run: no online run starts, and the run is cancelled, since it had not ended yet.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aCancelBetweenTheOfflineMissAndTheOnlineRunStopsTheRun(@TempDir Path dir) throws Exception {
        TestRunner runner = new TestRunner(dir, missingOffline(dir).toString(), NO_KEYS,
                dir.resolve("target/t.log"), dir.resolve("target/surefire-reports"), BOTH, List.of());
        ContinuousTesting.Launched launched = runner.launch(List.of());
        long offline = writtenPid(dir.resolve("offline.pid"));
        assertTrue(goneWithin(offline, Duration.ofSeconds(5)), "the offline run");

        launched.cancel();

        assertTrue(launched.cancelled());
        assertEquals(1, launched.waitFor());
        assertFalse(Files.exists(dir.resolve("online.txt")), "no online run after the cancel");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void cancellingKillsTheWholeProcessTree(@TempDir Path dir) throws Exception {
        Path maven = script(dir, "sleep 60 &\necho $! > child.pid\nwait\n");
        TestRunner runner = new TestRunner(dir, maven.toString(), NO_KEYS, dir.resolve("target/t.log"),
                dir.resolve("target/surefire-reports"), BOTH, List.of());
        ContinuousTesting.Launched launched = runner.launch(List.of());
        long child = writtenPid(dir.resolve("child.pid"));

        launched.cancel();

        assertTrue(goneWithin(child, Duration.ofSeconds(5)), "the forked test JVM");
        assertNotEquals(0, launched.waitFor());
    }

    /**
     * #138: a cancel waits for the root Maven process only. A descendant that outlives it, such as a JVM ignoring
     * SIGTERM or a zombie that a container's PID 1 never reaps, is killed at once instead of costing the whole grace
     * period, which blocked the reload loop of vidocq:dev.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    @Timeout(30)
    void aDescendantThatIgnoresTheTermSignalDoesNotDelayTheCancel(@TempDir Path dir) throws Exception {
        // The child writes its own pid once its trap is set: the cancel below always meets a child ignoring TERM.
        Path maven = script(dir, "sh -c 'trap \"\" TERM; echo $$ > child.pid; while :; do sleep 0.1; done' &\nwait\n");
        TestRunner runner = new TestRunner(dir, maven.toString(), NO_KEYS, dir.resolve("target/t.log"),
                dir.resolve("target/surefire-reports"), BOTH, List.of());
        ContinuousTesting.Launched launched = runner.launch(List.of());
        long child = writtenPid(dir.resolve("child.pid"));

        long t0 = System.nanoTime();
        launched.cancel();
        long millis = (System.nanoTime() - t0) / 1_000_000;

        assertTrue(millis < TestRunner.GRACE.toMillis() / 2, "the cancel took " + millis + " ms");
        // SIGKILL is delivered asynchronously: give the kernel a moment, far below the grace period.
        assertTrue(goneWithin(child, Duration.ofSeconds(2)), "the descendant that ignored SIGTERM");
    }

    /** The pid the script wrote to {@code pidFile}, once it is there. */
    private static long writtenPid(Path pidFile) throws Exception {
        assertTrue(Poll.until(PID_TIMEOUT, () -> Files.exists(pidFile) && !Files.readString(pidFile).isBlank()),
                "the script writes the pid of its child");
        return Long.parseLong(Files.readString(pidFile).strip());
    }

    /**
     * {@link #gone} once the process had time to die: a signal is delivered, and acted on, after
     * {@code destroy} returns, so a check made right after the cancel races the kernel on a busy runner.
     */
    private static boolean goneWithin(long pid, Duration timeout) throws Exception {
        return Poll.until(timeout, () -> gone(pid));
    }

    /**
     * Whether {@code pid} is dead. On Linux a killed process that nobody reaps stays a zombie, which {@link
     * ProcessHandle#isAlive} still reports alive: in a container without an init process, the orphaned grandchild
     * is re-parented to a PID 1 that never reaps it. A zombie runs nothing and holds nothing: it counts as gone. So
     * does a process reaped between the two checks: reading its {@code /proc} entry then fails with "No such process".
     */
    private static boolean gone(long pid) throws Exception {
        Optional<ProcessHandle> handle = ProcessHandle.of(pid);
        if (handle.isEmpty() || !handle.get().isAlive()) {
            return true;
        }
        Path stat = Path.of("/proc", Long.toString(pid), "stat");
        if (!Files.isReadable(stat)) {
            return false;
        }
        String line;
        try {
            line = Files.readString(stat);
        } catch (IOException _) {
            return true;
        }
        return line.substring(line.lastIndexOf(')') + 2).startsWith("Z");
    }

    /** #138: only a compiler failure in the log makes a run without report a compile error. */
    @Test
    void theLogTellsACompilerFailureFromAnyOtherFailure(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("vidocq-dev-tests.log");

        assertFalse(TestRunner.compilationFailed(log), "no log at all");
        Files.writeString(log, "[ERROR] COMPILATION ERROR : \n[ERROR] /a/B.java:[3,1] ';' expected\n");
        assertTrue(TestRunner.compilationFailed(log));
        Files.writeString(log, "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.15.0:"
                + "testCompile (default-testCompile) on project app: Compilation failure\n");
        assertTrue(TestRunner.compilationFailed(log));
        Files.writeString(log, "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.5.5:test:"
                + " Cannot access central in offline mode and the artifact surefire-junit-platform has not been"
                + " downloaded from it before.\n");
        assertFalse(TestRunner.compilationFailed(log));
    }

    /** BUG-20261106-01: both ways Maven says an artifact is missing offline, and nothing else, are a miss. */
    @Test
    void theLogTellsAnArtifactMissingOfflineFromAnyOtherFailure(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("vidocq-dev-tests.log");

        assertFalse(TestRunner.missedOffline(log), "no log at all");
        Files.writeString(log, OFFLINE_MISS);
        assertTrue(TestRunner.missedOffline(log));
        Files.writeString(log, "[ERROR] Plugin org.apache.maven.plugins:maven-surefire-plugin:3.5.5 or one of its"
                + " dependencies could not be resolved: The repository system is offline but the artifact"
                + " org.apache.maven.surefire:surefire-junit-platform:jar:3.5.5 is not available in the local"
                + " repository.\n");
        assertTrue(TestRunner.missedOffline(log));
        Files.writeString(log, "[ERROR] COMPILATION ERROR : \n[ERROR] /a/B.java:[3,1] ';' expected\n");
        assertFalse(TestRunner.missedOffline(log));
        Files.writeString(log, "[ERROR] Tests run: 3, Failures: 1, Errors: 0, Skipped: 0\n");
        assertFalse(TestRunner.missedOffline(log));
    }
}
