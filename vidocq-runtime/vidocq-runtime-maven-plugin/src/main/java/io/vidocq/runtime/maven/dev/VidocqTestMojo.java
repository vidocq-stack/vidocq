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
import io.vidocq.runtime.devservices.host.ApplicationFiles;
import io.vidocq.runtime.devservices.host.DevServicesException;
import io.vidocq.runtime.devservices.host.DevServicesFlag;
import io.vidocq.runtime.devservices.host.DevServicesSession;
import io.vidocq.runtime.maven.dev.TestResults.Trigger;
import io.vidocq.runtime.maven.PomProject;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * {@code vidocq:test} (#122, spec §4): the application's tests on every change, without the application. No child
 * JVM, no dev console, no debug agent: the goal opens the dev services session once, runs every test, then watches
 * the main and test directories and runs them again on each change, a new change cancelling the run in flight. A
 * main change needs no separate recompile: the run's {@code process-test-classes} compiles and indexes the main sources.
 *
 * <p>Each run prints a summary; with a console, {@code r} runs every test, {@code f} the failed ones and {@code q}
 * quits. Ctrl+C always stops the goal, its run and its dev services.
 *
 * <p>With {@code -Dvidocq.test.once=true} ({@code vidocq test --once}) the goal does not watch: it runs every test
 * once, stops the dev services, and ends with the verdict, so that a script or a CI job gets an exit status.
 *
 * <p>The goal resolves the test dependencies at start, dev services on or off: the PostgreSQL dev service looks for
 * its driver on that class path, and the tests it forks need the same resolution anyway, so an unresolvable
 * dependency (an unbuilt reactor module, offline) fails here rather than at the first run (#166).
 */
@SuppressWarnings("java:S1874") // requiresDirectInvocation is deprecated: it says what the hand-written descriptor does
@Mojo(name = "test", defaultPhase = LifecyclePhase.NONE, requiresDependencyResolution = ResolutionScope.TEST,
        requiresDirectInvocation = true, threadSafe = false)
public class VidocqTestMojo extends AbstractMojo {

    /** The dev services host this goal is. */
    static final String HOST = "vidocq:test";

    /** Main directories to watch, relative to the project base dir. */
    @Parameter(property = "vidocq.dev.watchDirs", defaultValue = "src/main/java,src/main/resources")
    private String watchDirs;

    /** Test directories to watch, relative to the project base dir. */
    @Parameter(property = "vidocq.dev.testWatchDirs", defaultValue = "src/test/java,src/test/resources")
    private String testWatchDirs;

    /** Debounce window in milliseconds — collapses bursts of editor saves. */
    @Parameter(property = "vidocq.dev.debounceMillis", defaultValue = "250")
    private long debounceMillis;

    /**
     * Where the JDK's file watcher polls, as on macOS every 2 s, how often the watcher reads the file times itself,
     * in milliseconds; {@code 0} keeps the JDK's watcher (Vidocq/vidocq#651).
     */
    @Parameter(property = "vidocq.dev.watchPollMillis", defaultValue = "200")
    private long watchPollMillis;

    /**
     * Provision dev-mode services for the tests, as {@code vidocq:dev} does. Unset by default: then
     * {@code vidocq.dev.devServices} in the application's files decides, else on.
     */
    @Parameter(property = "vidocq.dev.devServices")
    private Boolean devServices;

    /**
     * Run every test once and end with the verdict (the build fails when a test does) instead of watching the
     * sources: for CI and scripts, which a watch mode never gives back to.
     */
    @Parameter(property = "vidocq.test.once", defaultValue = "false")
    private boolean once;

    @Parameter(defaultValue = "${project.build.outputDirectory}", readonly = true)
    private File classesDir;

    @Parameter(defaultValue = "${project.basedir}", readonly = true)
    private File baseDir;

    @Parameter(defaultValue = "${project.build.directory}", readonly = true)
    private File buildDir;

    /** The project, for its test class path: where the PostgreSQL dev service looks for its driver. */
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (PomProject.skipped(project, "test", getLog())) {
            return;
        }
        Path projectDir = baseDir.toPath();
        List<Path> mainDirs = VidocqDevMojo.parseDirs(projectDir, watchDirs);
        List<Path> testDirs = VidocqDevMojo.parseDirs(projectDir, testWatchDirs);
        Function<String, Optional<String>> files = ApplicationFiles.of(classesDir.toPath(), Map.of(), projectDir);
        final DevServicesSession session = openDevServices(projectDir, files);
        Map<String, String> testProps = new LinkedHashMap<>();
        if (session != null) {
            session.foldInto(testProps);
        }
        boolean keys = !once && TerminalControls.attached();
        CompletableFuture<TestResults> verdict = new CompletableFuture<>();
        ContinuousTesting testing = continuousTesting(projectDir, testProps, reporter(keys, verdict));

        Thread mainThread = Thread.currentThread();
        Thread hook = new Thread(() -> {
            mainThread.interrupt();
            shutdown(testing, session);
        }, "vidocq-test-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);

        if (once) {
            runOnce(testing, session, hook, verdict);
            return;
        }
        try (SourceWatcher watcher = SourceWatcher.on(mainDirs, testDirs, Duration.ofMillis(debounceMillis),
                Duration.ofMillis(watchPollMillis))) {
            getLog().info("Vidocq test — watching " + mainDirs + " and " + testDirs
                    + (keys ? "" : "; no console, so no keys: Ctrl+C to stop"));
            testing.start();
            testing.changed(Trigger.RUN_ALL, TestControl.ReadyGate.NOW);
            if (keys) {
                listenToKeys(testing, watcher);
            }
            while (!Thread.currentThread().isInterrupted()) {
                SourceWatcher.Change change = watcher.awaitChanges();
                if (change == null) {
                    break; // watcher closed: q, or the end
                }
                testing.changed(change.main() ? Trigger.CHANGE : Trigger.TEST_CHANGE, TestControl.ReadyGate.NOW);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            getLog().info("Vidocq test interrupted — shutting down.");
        } catch (IOException e) {
            throw new MojoExecutionException("Continuous testing initialisation failed", e);
        } finally {
            shutdown(testing, session);
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException _) {
                // shutdown already in progress
            }
        }
    }

    /** The runs of the tests: Maven in a child process. Overridden by the unit test, which has none to start. */
    // package-private for the unit test.
    ContinuousTesting continuousTesting(Path projectDir, Map<String, String> testProps,
            Consumer<TestResults> onResult) {
        SecretsRoute.overrides(project).forEach(warning -> getLog().warn("Tests: " + warning));
        return ContinuousTesting.forProject(projectDir, buildDir.toPath(),
                TestServices.routed(TestServices.fixed(testProps), SecretsRoute.of(project, getLog()::warn)),
                testOutputs(), onResult, getLog()::info, getLog()::warn);
    }

    /**
     * The outputs the runs build: both, since the goal has no recompile of its own and a run is the only build of
     * the project. What a run that a change stopped wrote there is deleted before the next run (BUG-20261117-01).
     * Each output comes with the sources of the project it is compiled from: one saved while a run compiled it is
     * compiled by the next run (BUG-20261117-03).
     */
    // package-private for the unit test.
    TestOutputs testOutputs() {
        Path build = buildDir.toPath();
        return TestOutputs.ofVidocqTest(
                new TestOutputs.Output(classesDir.toPath(),
                        VidocqDevMojo.projectSourceRoots(project.getCompileSourceRoots(), build)),
                new TestOutputs.Output(Path.of(project.getBuild().getTestOutputDirectory()),
                        VidocqDevMojo.projectSourceRoots(project.getTestCompileSourceRoots(), build)));
    }

    /** The dev services session of the tests, or {@code null} when they are off. */
    private DevServicesSession openDevServices(Path projectDir, Function<String, Optional<String>> files)
            throws MojoExecutionException {
        if (!devServicesEnabled(files)) {
            return null;
        }
        ApplicationClasspath classpath = new ApplicationClasspath(testClasspath());
        try {
            return DevServicesSession.open(HOST, projectDir, new LinkedHashMap<>(), files,
                    ApplicationFiles.allOf(classesDir.toPath(), Map.of(), projectDir), classpath::contains,
                    new MavenSystemLogger(getLog()));
        } catch (DevServicesException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
    }

    /** Prints each result, and hands the first complete one to {@code verdict} for the one-shot run. */
    private Consumer<TestResults> reporter(boolean keys, CompletableFuture<TestResults> verdict) {
        return result -> {
            TestSummaryPrinter.lines(result, true, keys).forEach(getLog()::info);
            if (result.state().complete()) {
                verdict.complete(result);
            }
        };
    }

    /** The single run of {@code vidocq.test.once}: every test, then the verdict, the dev services stopped either way. */
    // package-private for the unit test.
    void runOnce(ContinuousTesting testing, DevServicesSession session, Thread hook,
            CompletableFuture<TestResults> verdict) throws MojoExecutionException, MojoFailureException {
        try {
            getLog().info("Vidocq test — running every test once");
            testing.start();
            testing.changed(Trigger.RUN_ALL, TestControl.ReadyGate.NOW);
            String failure = failure(verdict.get());
            if (failure != null) {
                throw new MojoFailureException(failure);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new MojoExecutionException("Vidocq test interrupted");
        } catch (ExecutionException e) {
            throw new MojoExecutionException("Vidocq test failed: " + e.getCause(), e);
        } finally {
            shutdown(testing, session);
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException _) {
                // shutdown already in progress
            }
        }
    }

    /** Why {@code result} makes the one-shot run fail, or {@code null} when it passed (or had no test to run). */
    // package-private for the unit test.
    static String failure(TestResults result) {
        return switch (result.state()) {
            case PASSED, NO_TESTS -> null;
            case FAILED -> result.counts().failures() + result.counts().errors() + " of "
                    + result.counts().run() + " test(s) failed";
            case COMPILE_ERROR -> "the code does not compile";
            case ERROR, RUNNING, CANCELLED -> "the test run did not complete (" + result.state().wire()
                    + "), see the log of the run";
        };
    }

    /** Reads the keys on the daemon thread {@code vidocq-test-keys}; {@code q} closes the watcher. */
    private void listenToKeys(ContinuousTesting testing, SourceWatcher watcher) {
        TerminalControls controls = new TerminalControls(System.in, command -> {
            switch (command) {
                case RUN_ALL -> testing.request(Trigger.RUN_ALL);
                case RERUN_FAILED -> {
                    String outcome = testing.request(Trigger.RERUN_FAILED);
                    if (!ContinuousTesting.QUEUED.equals(outcome)) {
                        getLog().info("Tests: " + outcome);
                    }
                }
                case QUIT -> {
                    try {
                        watcher.close();
                    } catch (IOException _) {
                        // the loop ends anyway
                    }
                }
            }
        });
        Thread.ofPlatform().name("vidocq-test-keys").daemon(true).start(controls);
    }

    /** {@code vidocq.dev.devServices}: the explicit value, then the application's files, then on. */
    // package-private for the unit test.
    boolean devServicesEnabled(Function<String, Optional<String>> files) throws MojoExecutionException {
        try {
            return DevServicesFlag.enabled(Optional.ofNullable(devServices).map(String::valueOf), files, true);
        } catch (IllegalArgumentException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
    }

    /**
     * Stops the tests, then the dev services, {@code synchronized} on this mojo: the shutdown hook and {@code
     * finally} both call it, and {@link ContinuousTesting#close()} returns at once to its second caller. Without the
     * lock, that caller would go on to stop the containers while the first one still kills the test process (#138).
     */
    synchronized void shutdown(ContinuousTesting testing, DevServicesSession session) {
        testing.close();
        closeDevServices(session);
    }

    /** Closes {@code session} once, the shutdown hook and {@code finally} waiting for each other (#123). */
    synchronized void closeDevServices(DevServicesSession session) {
        if (session != null) {
            session.close();
        }
    }

    /**
     * The test class path the tests run against (spec 2026-09-29-devservice-postgres-kind §5): an application on
     * PostgreSQL at runtime and on H2 in its tests is seen as its tests are. Empty without a project, as in the unit
     * tests that build this mojo by hand.
     */
    // package-private for the unit test.
    List<Path> testClasspath() throws MojoExecutionException {
        if (project == null) {
            return List.of();
        }
        try {
            List<Path> entries = new ArrayList<>();
            for (String element : project.getTestClasspathElements()) {
                entries.add(Path.of(element));
            }
            return entries;
        } catch (DependencyResolutionRequiredException e) {
            throw new MojoExecutionException("vidocq:test needs the test class path: " + e.getMessage(), e);
        }
    }

    void setDirectories(File baseDir, File classesDir, File buildDir) {
        this.baseDir = baseDir;
        this.classesDir = classesDir;
        this.buildDir = buildDir;
    }

    void setWatchDirs(String watchDirs, String testWatchDirs) {
        this.watchDirs = watchDirs;
        this.testWatchDirs = testWatchDirs;
    }

    void setOnce(boolean once) {
        this.once = once;
    }

    void setProject(MavenProject project) {
        this.project = project;
    }

    void setDevServices(Boolean devServices) {
        this.devServices = devServices;
    }
}
