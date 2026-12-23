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

import io.vidocq.runtime.devservices.host.ApplicationClasspath;
import io.vidocq.runtime.maven.TestThreads;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class VidocqTestMojoTest {

    private static final Function<String, Optional<String>> NO_FILES = key -> Optional.empty();
    private static final Function<String, Optional<String>> OFF_IN_FILES =
            key -> key.equals("vidocq.dev.devServices") ? Optional.of("false") : Optional.empty();

    @Test
    void devServicesAreOnByDefaultOffInTheFilesAndTheExplicitValueWins() throws Exception {
        VidocqTestMojo mojo = new VidocqTestMojo();

        assertTrue(mojo.devServicesEnabled(NO_FILES));
        assertFalse(mojo.devServicesEnabled(OFF_IN_FILES));
        mojo.setDevServices(true);
        assertTrue(mojo.devServicesEnabled(OFF_IN_FILES));
    }

    /** The PostgreSQL dev service looks for its driver where the tests run: the test class path (spec §5). */
    @Test
    void theDevServicesSeeTheTestClassPath(@TempDir Path dir) throws Exception {
        Path testClasses = dir.resolve("target/test-classes");
        Files.createDirectories(testClasses.resolve("org/postgresql"));
        Files.write(testClasses.resolve("org/postgresql/Driver.class"), new byte[0]);
        Path classes = dir.resolve("target/classes");
        VidocqTestMojo mojo = new VidocqTestMojo();
        mojo.setProject(new MavenProject() {
            @Override
            public List<String> getTestClasspathElements() {
                return List.of(testClasses.toString(), classes.toString());
            }
        });

        assertEquals(List.of(testClasses, classes), mojo.testClasspath());
        assertTrue(new ApplicationClasspath(mojo.testClasspath()).contains("org.postgresql.Driver"));
        assertEquals(List.of(), new VidocqTestMojo().testClasspath(), "no project: an empty class path");
    }

    /**
     * BUG-20261117-01: {@code vidocq:test} has no recompile of its own. Its runs are the only build of the project:
     * they build the main output and the test one, and skip nothing.
     */
    @Test
    void theRunsBuildTheMainOutputAndTheTestOne(@TempDir Path dir) {
        Path classes = dir.resolve("target/classes");
        Path testClasses = dir.resolve("target/test-classes");
        Path sources = dir.resolve("src/main/java");
        Path testSources = dir.resolve("src/test/java");
        MavenProject project = new MavenProject();
        project.getBuild().setTestOutputDirectory(testClasses.toString());
        project.addCompileSourceRoot(sources.toString());
        project.addCompileSourceRoot(dir.resolve("target/generated-sources/annotations").toString());
        project.addTestCompileSourceRoot(testSources.toString());
        project.addTestCompileSourceRoot(dir.resolve("target/generated-test-sources/test-annotations").toString());
        VidocqTestMojo mojo = new VidocqTestMojo();
        mojo.setDirectories(dir.toFile(), classes.toFile(), dir.resolve("target").toFile());
        mojo.setProject(project);

        assertEquals(TestOutputs.ofVidocqTest(new TestOutputs.Output(classes, List.of(sources)),
                        new TestOutputs.Output(testClasses, List.of(testSources))),
                mojo.testOutputs(), "each output with the sources a developer saves: not the generated ones"
                        + " (BUG-20261117-03)");
    }

    /**
     * BUG-20261117-01, as the goal wires it: the Maven of a run gets no switch that keeps it away from an output.
     * That Maven is a wrapper here, which writes its arguments down.
     */
    @Test
    @Timeout(30)
    void theMavenOfARunIsToldToSkipNothing(@TempDir Path dir) throws Exception {
        assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "a POSIX mvnw");
        Path mvnw = Files.writeString(dir.resolve("mvnw"),
                "#!/bin/sh\necho \"$@\" > \"$(dirname \"$0\")/arguments.txt\"\nexit 0\n");
        assertTrue(mvnw.toFile().setExecutable(true));
        MavenProject project = new MavenProject();
        project.getBuild().setTestOutputDirectory(dir.resolve("target/test-classes").toString());
        VidocqTestMojo mojo = new VidocqTestMojo();
        mojo.setDirectories(dir.toFile(), dir.resolve("target/classes").toFile(), dir.resolve("target").toFile());
        mojo.setProject(project);
        CompletableFuture<TestResults> ended = new CompletableFuture<>();

        try (ContinuousTesting testing = mojo.continuousTesting(dir, Map.of(), ended::complete)) {
            testing.start();
            testing.changed(TestResults.Trigger.RUN_ALL, TestControl.ReadyGate.NOW);
            ended.get(20, TimeUnit.SECONDS);
        }

        String arguments = Files.readString(dir.resolve("arguments.txt"));
        assertTrue(arguments.contains("process-test-classes surefire:test"), arguments);
        assertFalse(arguments.contains("skip"), arguments);
    }

    @Test
    void closingNoSessionIsHarmless() {
        assertDoesNotThrow(() -> new VidocqTestMojo().closeDevServices(null));
    }

    /**
     * #138: Ctrl+C runs the shutdown hook while execute() reaches its finally. The second caller must not return, and
     * go on to stop the dev services, while the first is still killing the test process.
     */
    @Test
    @Timeout(20)
    void aSecondShutdownWaitsForTheFirstToFinishKillingTheTests(@TempDir Path dir) throws Exception {
        AtomicBoolean killed = new AtomicBoolean();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch killing = new CountDownLatch(1);
        CountDownLatch killMayEnd = new CountDownLatch(1);
        CompletableFuture<Integer> exit = new CompletableFuture<>();
        ContinuousTesting testing = new ContinuousTesting(tests -> {
            running.countDown();
            return new ContinuousTesting.Launched() {
                @Override
                public int waitFor() throws InterruptedException {
                    try {
                        return exit.get();
                    } catch (java.util.concurrent.ExecutionException e) {
                        throw new IllegalStateException(e);
                    }
                }

                @Override
                public void cancel() {
                    killing.countDown();
                    try {
                        killMayEnd.await(5, TimeUnit.SECONDS); // a slow kill: it ends when the test says so
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    killed.set(true);
                    exit.complete(143);
                }

                @Override
                public boolean cancelled() {
                    return true;
                }
            };
        }, since -> SurefireReports.Reports.NONE, () -> false,
                new ContinuousTesting.Results(dir.resolve("r.json"), "log"), result -> {}, warning -> {},
                Clock.systemUTC());
        testing.start();
        testing.changed(TestResults.Trigger.RUN_ALL, TestControl.ReadyGate.NOW);
        running.await();
        VidocqTestMojo mojo = new VidocqTestMojo();

        Thread hook = Thread.ofPlatform().start(() -> mojo.shutdown(testing, null));
        assertTrue(killing.await(5, TimeUnit.SECONDS), "the hook is killing the test process");
        Thread finallyBlock = Thread.ofPlatform().start(() -> mojo.shutdown(testing, null));
        TestThreads.awaitState(finallyBlock, Thread.State.BLOCKED); // it waits for the hook, or it has returned
        killMayEnd.countDown();
        finallyBlock.join();

        assertTrue(killed.get(), "the finally returned before the hook finished killing the test process");
        hook.join();
    }

    private static TestResults result(TestResults.State state, TestResults.Counts counts) {
        return new TestResults(state, TestResults.Trigger.RUN_ALL, java.time.Instant.EPOCH, 1, counts, List.of(), "",
                null);
    }

    @Test
    void theOneShotRunFailsOnlyWhenATestOrTheBuildFails() {
        assertEquals(null, VidocqTestMojo.failure(result(TestResults.State.PASSED, new TestResults.Counts(3, 0, 0, 0))));
        assertEquals(null, VidocqTestMojo.failure(result(TestResults.State.NO_TESTS, TestResults.Counts.NONE)));
        assertEquals("2 of 5 test(s) failed",
                VidocqTestMojo.failure(result(TestResults.State.FAILED, new TestResults.Counts(5, 1, 1, 0))));
        assertEquals("the code does not compile",
                VidocqTestMojo.failure(result(TestResults.State.COMPILE_ERROR, TestResults.Counts.NONE)));
        assertTrue(VidocqTestMojo.failure(result(TestResults.State.ERROR, TestResults.Counts.NONE))
                .contains("did not complete"));
    }
}
