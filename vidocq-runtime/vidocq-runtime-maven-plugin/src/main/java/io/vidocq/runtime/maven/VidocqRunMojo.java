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
package io.vidocq.runtime.maven;

import io.vidocq.runtime.core.LayerSplit;
import io.vidocq.runtime.devservices.host.ApplicationClasspath;
import io.vidocq.runtime.devservices.host.ApplicationFiles;
import io.vidocq.runtime.devservices.host.DevServicesException;
import io.vidocq.runtime.devservices.host.DevServicesFlag;
import io.vidocq.runtime.devservices.host.DevServicesSession;
import io.vidocq.runtime.devservices.host.StateFile;
import io.vidocq.runtime.maven.dev.ChildJvm;
import io.vidocq.runtime.maven.dev.RecompileRunner;
import io.vidocq.runtime.maven.dev.DevServicesExtensionJar;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Execute;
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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Runs the application once, in a forked JVM, the way the production launcher does — and the way an
 * IDE should: the goal forks the lifecycle up to {@code process-classes}, so {@code mvn vidocq:run}
 * alone compiles the module <em>and</em> runs {@code vidocq:generate}, whose bean index covers the beans
 * of the dependency jars. An IDE Run that builds with the IDE never runs {@code vidocq:generate} and the
 * server answers 404 (Vidocq/vidocq#83); a Run that is a Maven run of this goal cannot.
 *
 * <p>{@code vidocq run} runs this goal, under its name ({@code vidocq start} until 0.4.0, still accepted;
 * Vidocq/vidocq#779).</p>
 *
 * <p>The child JVM has exactly the shape of the one {@code vidocq:dev} forks — module path, resolved
 * {@code ALL-MODULE-PATH}, application classes handed to the runtime through {@code -Dvidocq.app.path},
 * inherited I/O — without the source watcher, the reload file and {@code -Dvidocq.profile=dev}. The goal
 * blocks until the application exits, propagates its exit code, and stops it on Ctrl+C.
 *
 * <pre>mvn vidocq:run
 * mvn vidocq:run -Dvidocq.run.debug=true
 * mvn vidocq:run -Dvidocq.run.args="--port 8081"</pre>
 */
@SuppressWarnings("java:S1874") // requiresDirectInvocation is deprecated: it says what the hand-written descriptor does
@Mojo(name = "run",
        defaultPhase = LifecyclePhase.NONE,
        requiresDependencyResolution = ResolutionScope.RUNTIME,
        requiresDirectInvocation = true,
        threadSafe = true)
@Execute(phase = LifecyclePhase.PROCESS_CLASSES)
public class VidocqRunMojo extends AbstractMojo {

    private static final String PREFIX = "Vidocq run: ";

    /**
     * Command-line properties that configure a goal of this plugin, never the application: they stay in the
     * Maven JVM. Everything else under {@code vidocq.} is forwarded to the child (see {@link #forwarded}).
     * {@code VidocqRunMojoTest.noSettingOfThePluginIsForwarded} checks the plugin descriptor against both lists.
     */
    private static final List<String> BUILD_PREFIXES = List.of("vidocq.run.", "vidocq.dev.", "vidocq.idea.",
            "vidocq.docker.", "vidocq.jlink.", "vidocq.checkpom.", "vidocq.moduleinfo.", "vidocq.package.",
            "vidocq.generate.", "vidocq.test.", "vidocq.doctor.", "vidocq.vscode.", "vidocq.eclipse.",
            "vidocq.buildInfo.", "vidocq.extensions.", "vidocq.moduleProvides.", "vidocq.migrate.");

    /** As {@link #BUILD_PREFIXES}; the two settings of the split, which the goal makes (Vidocq/vidocq#663), too. */
    private static final List<String> BUILD_KEYS = List.of("vidocq.mainModule", "vidocq.mainClass",
            "vidocq.appName", "vidocq.appVersion", "vidocq.appDescription", "vidocq.compress", "vidocq.distDir",
            "vidocq.distName", "vidocq.icon", "vidocq.installerDir", "vidocq.jpackageType", "vidocq.jvmArgs",
            "vidocq.launcher", "vidocq.runtimeImage", "vidocq.scriptName", "vidocq.stripDebug", "vidocq.vendor",
            "vidocq.freezeExtensions", "vidocq.includeResources", "vidocq.startExtensions",
            LayerSplit.MODE_PROPERTY, LayerSplit.KEEP_PROPERTY);

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession session;

    /**
     * Java module containing the main class. Required — Vidocq apps are always launched on the module
     * path, never the class path.
     */
    @Parameter(property = "vidocq.mainModule")
    private String mainModule;

    /**
     * Fully-qualified main class. Optional: when omitted, the runtime links on the
     * {@code ModuleMainClass} attribute baked into the application's {@code module-info.class}.
     */
    @Parameter(property = "vidocq.mainClass")
    private String mainClass;

    /** Extra JVM args passed verbatim to the child (split on whitespace). */
    @Parameter(property = "vidocq.run.jvmArgs", defaultValue = "")
    private String extraJvmArgs;

    /** Application arguments, appended after the main module (split on whitespace). */
    @Parameter(property = "vidocq.run.args", defaultValue = "")
    private String appArgs;

    /**
     * Extra {@code -Dkey=value} system properties for the child, as {@code key=value,key2=value2}. A
     * {@code -Dvidocq.*} on the Maven command line reaches the application by itself.
     */
    @Parameter(property = "vidocq.run.systemProperties", defaultValue = "")
    private String extraSystemProperties;

    /**
     * Open a JDWP debug agent on the child JVM and print its address. Off by default — unlike
     * {@code vidocq:dev}, {@code vidocq:run} is also how the application runs in CI and in scripts.
     */
    @Parameter(property = "vidocq.run.debug", defaultValue = "false")
    private boolean debug;

    /** The debug port property, named by the warning of a busy default port and by the failure of a busy set one. */
    static final String DEBUG_PORT_KEY = "vidocq.run.debug.port";

    /**
     * JDWP listen port for the debug agent. Unset by default: the agent then listens on
     * {@link JdwpAgent#DEFAULT_PORT}, or on a free port with a warning when another process holds it. A port set
     * here, in the pom or with {@code -D} is never replaced: the goal fails when it is busy. {@code 0} lets the JVM
     * choose one.
     */
    @Parameter(property = DEBUG_PORT_KEY)
    private Integer debugPort;

    /**
     * The interface the debug agent listens on. The loopback interface by default: whoever reaches the agent
     * can run any code in the child JVM. {@code *} or {@code 0.0.0.0} opens it on every interface, an address
     * or a host name on that one — with a warning, since the debugger is then reachable from the network.
     */
    @Parameter(property = "vidocq.run.debug.host", defaultValue = JdwpAgent.DEFAULT_HOST)
    private String debugHost;

    /** Suspend the child JVM until a debugger attaches ({@code suspend=y}), to debug boot itself. */
    @Parameter(property = "vidocq.run.debug.suspend", defaultValue = "false")
    private boolean debugSuspend;

    /**
     * Grace period given to the child after {@link Process#destroy()} — on Ctrl+C, or when the build is
     * interrupted — before it is force-killed.
     */
    @Parameter(property = "vidocq.run.gracePeriodMillis", defaultValue = "5000")
    private long gracePeriodMillis;

    /** Skip the goal entirely. */
    @Parameter(property = "vidocq.run.skip", defaultValue = "false")
    private boolean skip;

    /**
     * Provision dev-mode services (Postgres, Keycloak, …), the way {@code vidocq:dev} does — off by
     * default, since {@code vidocq:run} is also how the application runs in CI and in scripts, where
     * nothing should reach out for a container. Unset by default, so that a {@code vidocq.dev.devServices} entry
     * in the application's own files (spec §5) is read when neither {@code -D} nor the goal's configuration gives
     * one; see {@link #devServicesEnabled}.
     */
    @Parameter(property = "vidocq.dev.devServices")
    private Boolean devServices;

    /**
     * {@code all} (the default since 0.4.0): the application layer holds the project's classes and every dependency
     * outside the runtime's closure (Vidocq/vidocq#247). {@code classes}: it holds the project's classes only, the
     * dependencies stay on the module path. Left unset, a build that {@code all} cannot serve degrades to
     * {@code classes} with a warning; set explicitly, {@code all} fails it.
     */
    @Parameter(property = "vidocq.app.layer")
    private String appLayer;

    /** Comma-separated patterns ({@code module} or {@code groupId:artifactId}) kept in the parent layer under {@code all}. */
    @Parameter(property = "vidocq.app.layer.keep")
    private String appLayerKeep;

    @Parameter(defaultValue = "${project.build.outputDirectory}", readonly = true)
    private File classesDir;

    @Parameter(defaultValue = "${project.basedir}", readonly = true)
    private File baseDir;

    @Parameter(defaultValue = "${project.build.directory}", readonly = true)
    private File buildDir;

    /** This plugin's own resolved dependencies, keyed {@code groupId:artifactId} — {@link
     *  DevServicesExtensionJar} looks the dev services extension jar up here to add it to the child's
     *  module path. */
    @Parameter(defaultValue = "${plugin.artifactMap}", readonly = true)
    private Map<String, Artifact> pluginArtifactMap;

    /**
     * The dev services session started by this run, if any — set in {@link #execute()}, closed exactly
     * once whether the application exits normally ({@code execute()}'s {@code finally}) or is stopped by
     * Ctrl+C (the shutdown hook inside {@link #await}): whichever runs first clears the reference, so the
     * other finds it already {@code null}.
     */
    private final AtomicReference<DevServicesSession> devServicesSession = new AtomicReference<>();

    /** The port of an unset {@link #debugPort}: {@link JdwpAgent#DEFAULT_PORT}, another one in the unit tests only. */
    private int defaultDebugPort = JdwpAgent.DEFAULT_PORT;

    /** The agent {@link #checkDebugPort} settled on, {@code null} before it ran or without an agent. */
    private JdwpAgent checkedAgent;

    @Override
    public void execute() throws MojoExecutionException {
        if (PomProject.skipped(project, "run", getLog())) {
            return;
        }
        if (skip) {
            getLog().info(PREFIX + "skipped (vidocq.run.skip=true)");
            return;
        }
        checkDebugPort();
        LayerSplit.Mode mode = ApplicationLaunch.effectiveMode(appLayer, true, "", message -> getLog().warn(PREFIX + message));
        PomProject.requireMainModule(mainModule, "run");
        Path projectDir = baseDir.toPath();
        Path build = buildDirPath();
        Path classes = classesDir.toPath();
        // An IDE build may have compiled target/classes without the annotation processors (Vidocq/vidocq#237).
        CompilerOutput.ensureComplete(build, classes, new RecompileRunner(projectDir)::run,
                message -> getLog().warn(PREFIX + message));
        mainClass = AnnotatedMainClass.resolve(mainClass, classesDir, message -> getLog().info(PREFIX + message));
        // Universal-loader mode, as vidocq:dev and the production launcher use it: the application
        // classes stay off the module path and boot in a Vauban-defined module layer.
        ApplicationLaunch.Layered launch = launchPaths(project, build, classes, mode,
                jar -> getLog().info(PREFIX + "using the modularized copy of " + jar.getFileName()),
                id -> getLog().warn(DevOnlyJars.droppedWarning(id)),
                new ApplicationLaunch.LayerOptions(LayerSplit.patterns(appLayerKeep), LayerSplit.requested(appLayer),
                        message -> getLog().warn(PREFIX + message)));
        mode = launch.mode();
        List<Path> modulePath = launch.modulePath();
        List<Path> appPath = launch.appPath();
        Map<String, String> systemProperties = buildSystemProperties();
        if (mode == LayerSplit.Mode.ALL) {
            getLog().info(PREFIX + ApplicationLaunch.layerSummary(appPath.size() - 1, launch.pinned().size()));
            launch.pinned().forEach((m, why) -> getLog().info(PREFIX + "  parent layer: " + m + " (" + why + ")"));
        }
        // The pins alone, which the startup report lists: the split is made here, and without a dev reload nothing
        // reads the mode in the application (Vidocq/vidocq#663).
        systemProperties.putAll(ApplicationLaunch.pinnedProperties(launch.pinned()));
        List<String> jvmArgs = buildJvmArgs();

        try {
            List<String> patchArgs = ApplicationLaunch.patchModuleArgs(project, build);
            if (!patchArgs.isEmpty()) {
                jvmArgs.addAll(patchArgs);
                getLog().info(PREFIX + patchArgs.size() / 2
                        + " --patch-module option(s) added for generated classes");
            }
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to compute --patch-module options", e);
        }

        getLog().info(PREFIX + "main module : " + mainModule
                + (mainClass != null && !mainClass.isBlank() ? ("/" + mainClass) : ""));

        DevServicesSession devs = null;
        Function<String, Optional<String>> applicationFiles = ApplicationFiles.of(classes, systemProperties, projectDir);
        if (devServicesEnabled(applicationFiles)) {
            // Resolved before open(): a missing extension/devconsole-spi jar must abort before any
            // container is started, never leave a running session with nothing left to close it.
            // Against what the module path kept: a dev-only jar the project declares was dropped above, so the
            // plugin's own copy must come back here.
            List<Path> extensionJars = DevServicesExtensionJar.resolve(pluginArtifactMap,
                    ApplicationLaunch.keptArtifacts(project.getArtifacts(), true));
            // What the child will see, taken before the dev services extension joins the module path (spec §5).
            ApplicationClasspath classpath = new ApplicationClasspath(ApplicationLaunch.classpathOf(
                    java.util.stream.Stream.concat(modulePath.stream(), appPath.stream()).toList(), classes));
            try {
                devs = DevServicesSession.open("vidocq:run", projectDir, systemProperties, applicationFiles,
                        ApplicationFiles.allOf(classes, systemProperties, projectDir), classpath::contains,
                        new io.vidocq.runtime.maven.dev.MavenSystemLogger(getLog()));
            } catch (DevServicesException e) {
                throw new MojoExecutionException(e.getMessage(), e);
            }
            handTo(systemProperties, devs);
            modulePath.addAll(extensionJars);
        }
        devServicesSession.set(devs);

        getLog().info(PREFIX + "module path entries: " + modulePath.size());
        logDebugAgent();

        try {
            await(ChildJvm.of(new ChildJvm.Application(modulePath, appPath, mainModule, mainClass), jvmArgs,
                    systemProperties, projectDir, splitArgs(appArgs)));
        } finally {
            closeDevServices();
        }
    }

    /** The module path and the application path of the child, by {@code vidocq.app.layer}. */
    // package-private for the unit test.
    static ApplicationLaunch.Layered launchPaths(MavenProject project, Path build, Path classes,
            LayerSplit.Mode mode, List<String> keep, Consumer<Path> modularized, Consumer<String> dropped)
            throws MojoExecutionException {
        return launchPaths(project, build, classes, mode, modularized, dropped,
                new ApplicationLaunch.LayerOptions(keep, true, message -> { }));
    }

    /**
     * {@link #launchPaths(MavenProject, Path, Path, LayerSplit.Mode, List, Consumer, Consumer)} for an {@code all}
     * that may be only the default: when it was not {@code requested}, what it cannot serve degrades with a warning.
     */
    // package-private for the unit test.
    static ApplicationLaunch.Layered launchPaths(MavenProject project, Path build, Path classes,
            LayerSplit.Mode mode, Consumer<Path> modularized, Consumer<String> dropped,
            ApplicationLaunch.LayerOptions options) throws MojoExecutionException {
        if (mode == LayerSplit.Mode.ALL) {
            return ApplicationLaunch.layered(project, build, classes, modularized, true, dropped, options);
        }
        return new ApplicationLaunch.Layered(
                ApplicationLaunch.modulePath(project, build, classes, true, modularized, true, dropped),
                ApplicationLaunch.appPath(classes, true), Map.of(), LayerSplit.Mode.CLASSES);
    }

    /**
     * Hands the session to the child: its injected keys where an explicit value does not already stand (each key so
     * taken marked {@code vidocq.dev.provided.<key>}, see {@link DevServicesSession#foldInto}), and the state file.
     */
    // package-private for the unit test.
    static void handTo(Map<String, String> systemProperties, DevServicesSession devs) {
        devs.foldInto(systemProperties);
        systemProperties.putIfAbsent(StateFile.PROPERTY, devs.stateFile().toAbsolutePath().toString());
    }

    /**
     * {@code vidocq.dev.devServices}, first match wins (spec §5, {@link DevServicesFlag}): the explicit value — a
     * {@code -D} or the goal's configuration — then the application's own files, then off. A project may so keep
     * {@code vidocq.dev.devServices=true} in {@code vidocq.properties} rather than pass the flag on every
     * {@code vidocq:run}, and still turn it off for one run with {@code -Dvidocq.dev.devServices=false}.
     */
    // package-private for the unit test.
    boolean devServicesEnabled(Function<String, Optional<String>> files) throws MojoExecutionException {
        try {
            return DevServicesFlag.enabled(Optional.ofNullable(devServices).map(String::valueOf), files, false);
        } catch (IllegalArgumentException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
    }

    /**
     * Closes the dev services session exactly once, and only returns to <em>either</em> caller after the
     * close has actually finished. The shutdown hook (Ctrl+C) and this {@code finally} block both call this
     * — {@code synchronized} so that whichever runs first performs the close while holding the lock, and the
     * other blocks on the same lock until it is released, instead of racing {@link
     * #devServicesSession}'s {@code getAndSet(null)} and returning immediately with the containers still
     * being torn down. A racing loser that merely saw {@code null} would let the JVM believe shutdown is
     * complete — and halt — while {@link DevServicesSession#close()} is still stopping containers on the
     * other thread (Testcontainers/Ryuk left to clean up, and the state file stuck at {@code "running"}).
     */
    // package-private for the unit test of the close-exactly-once wiring.
    synchronized void closeDevServices() {
        DevServicesSession running = devServicesSession.getAndSet(null);
        if (running != null) {
            running.close();
        }
    }

    /**
     * Starts the child, waits for it, and turns its exit code into the goal's result: zero passes, anything
     * else fails the build. Ctrl+C is not a failure — the shutdown hook stopped the application on purpose.
     */
    void await(ChildJvm child) throws MojoExecutionException {
        AtomicReference<ChildJvm> running = new AtomicReference<>();
        // Ctrl+C reaches Maven, not only the child: the hook stops the application the way a SIGTERM
        // would, so its own shutdown hooks drain before the JVM is force-killed.
        AtomicBoolean stopped = new AtomicBoolean();
        Thread hook = new Thread(() -> {
            stopped.set(true);
            stop(running.getAndSet(null));
            // Covers a JVM that exits (Ctrl+C) before execute()'s finally runs. closeDevServices() is
            // synchronized: if execute()'s finally is already closing the session on the main thread, this
            // call blocks until that close has fully finished before the hook (and the shutdown sequence)
            // can proceed.
            closeDevServices();
        }, "vidocq-run-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);

        int exitCode;
        try {
            long pid = child.start();
            running.set(child);
            getLog().info(PREFIX + "started, pid=" + pid + " (Ctrl+C to stop).");
            exitCode = child.waitFor();
        } catch (IOException e) {
            throw new MojoExecutionException("Cannot start the application JVM", e);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            stop(running.getAndSet(null));
            getLog().info(PREFIX + "interrupted — the application was stopped.");
            return; // NOSONAR java:S3626 - not redundant: exitCode is unassigned on this path
        } finally {
            running.set(null);
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException _) {
                // The hook is running: it stops the child itself.
            }
        }

        if (exitCode != 0 && !stopped.get()) {
            throw new MojoExecutionException(PREFIX + "the application exited with code " + exitCode
                    + ". Its own output, above, says why; the build fails because a non-zero exit code is a"
                    + " failed run.");
        }
        getLog().info(PREFIX + "the application exited with code " + exitCode + ".");
    }

    private void stop(ChildJvm child) {
        if (child == null) {
            return;
        }
        try {
            child.stop(Duration.ofMillis(gracePeriodMillis));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * {@code ${project.build.directory}}, falling back to the parent of the (always injected) classes
     * directory ({@code target/classes} → {@code target}) when Maven did not inject it.
     */
    private Path buildDirPath() {
        return (buildDir != null ? buildDir : classesDir.getParentFile()).toPath();
    }

    /**
     * The child's system properties: what {@code vidocq.run.systemProperties} declares, then every
     * {@code -Dvidocq.*} of the Maven command line that is not a build setting, then the colour policy.
     */
    private Map<String, String> buildSystemProperties() {
        Map<String, String> properties = new LinkedHashMap<>();
        if (extraSystemProperties != null && !extraSystemProperties.isBlank()) {
            for (String pair : extraSystemProperties.split(",", -1)) {
                int equals = pair.indexOf('=');
                if (equals > 0) {
                    properties.put(pair.substring(0, equals).strip(), pair.substring(equals + 1).strip());
                }
            }
        }
        forwarded(session == null ? new Properties() : session.getUserProperties()).forEach(properties::putIfAbsent);
        ConsoleColors.forChild(properties.containsKey(ConsoleColors.COLOR_KEY)).ifPresent(choice -> {
            properties.put(ConsoleColors.COLOR_KEY, choice.mode());
            getLog().debug(PREFIX + choice.logLine());
        });
        return properties;
    }

    /**
     * The {@code -Dvidocq.*} properties of the Maven command line that configure the application, not the
     * build: the child is another JVM, so they would not reach it otherwise. {@code vidocq:dev} forwards the
     * same set, so a key behaves the same whichever goal starts the application.
     */
    public static Map<String, String> forwarded(Properties userProperties) {
        Map<String, String> forwarded = new LinkedHashMap<>();
        for (String key : userProperties.stringPropertyNames()) {
            if (!key.startsWith("vidocq.") || BUILD_KEYS.contains(key)
                    || BUILD_PREFIXES.stream().anyMatch(key::startsWith)) {
                continue;
            }
            forwarded.put(key, userProperties.getProperty(key));
        }
        return forwarded;
    }

    /** The verbatim {@code vidocq.run.jvmArgs}, then the JDWP agent when {@link #debug} is on. */
    private List<String> buildJvmArgs() {
        List<String> args = splitArgs(extraJvmArgs);
        if (debug) {
            args.add(debugAgent().argument());
        }
        return args;
    }

    private JdwpAgent debugAgent() {
        return checkedAgent != null ? checkedAgent : JdwpAgent.of(debugHost, debugPort, defaultDebugPort, debugSuspend);
    }

    /**
     * Checks the debug port before the application JVM is forked, when {@link #debug} is on: a busy default port
     * moves the agent to a free one with a warning, a busy port the user set fails the goal
     * ({@link JdwpAgent#withFreePort}, BUG-20261114-03).
     */
    // package-private for the unit test.
    void checkDebugPort() throws MojoExecutionException {
        if (debug) {
            checkedAgent = debugAgent().withFreePort(debugPort != null, DEBUG_PORT_KEY,
                    warning -> getLog().warn(PREFIX + warning));
        }
    }

    /**
     * Announces the debug agent, when {@link #debug} is on, and warns when its host lets other machines reach
     * it.
     */
    // package-private for the tests of the warning.
    void logDebugAgent() {
        if (!debug) {
            return;
        }
        JdwpAgent agent = debugAgent();
        getLog().info(PREFIX + "debug agent (JDWP) on " + agent.where()
                + (debugSuspend ? " — the JVM suspends until a debugger attaches" : " — attach any time"));
        agent.exposure("vidocq.run.debug.host").ifPresent(warning -> getLog().warn(PREFIX + warning));
    }

    private static List<String> splitArgs(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(Arrays.asList(raw.strip().split("\\s+")));
    }

    // Package-private accessors used in unit tests — keep at the bottom so the execute() flow is the
    // first thing a reader sees.
    void setAppLayer(String appLayer) { this.appLayer = appLayer; }
    void setProject(MavenProject project) { this.project = project; }
    void setSession(MavenSession session) { this.session = session; }
    void setMainModule(String mainModule) { this.mainModule = mainModule; }
    void setMainClass(String mainClass) { this.mainClass = mainClass; }
    void setBaseDir(File baseDir) { this.baseDir = baseDir; }
    void setBuildDir(File buildDir) { this.buildDir = buildDir; }
    void setClassesDir(File classesDir) { this.classesDir = classesDir; }
    void setDevServices(Boolean devServices) { this.devServices = devServices; }
    void setPluginArtifactMap(Map<String, Artifact> pluginArtifactMap) { this.pluginArtifactMap = pluginArtifactMap; }
    void setDevServicesSession(DevServicesSession session) { this.devServicesSession.set(session); }
    void setExtraJvmArgs(String extraJvmArgs) { this.extraJvmArgs = extraJvmArgs; }
    void setAppArgs(String appArgs) { this.appArgs = appArgs; }
    void setExtraSystemProperties(String extraSystemProperties) { this.extraSystemProperties = extraSystemProperties; }
    void setSkip(boolean skip) { this.skip = skip; }
    void setGracePeriodMillis(long gracePeriodMillis) { this.gracePeriodMillis = gracePeriodMillis; }
    void setDebugOptions(boolean debug, Integer port, boolean suspend) {
        this.debug = debug;
        this.debugPort = port;
        this.debugSuspend = suspend;
    }
    void setDebugHost(String debugHost) { this.debugHost = debugHost; }
    void setDefaultDebugPort(int defaultDebugPort) { this.defaultDebugPort = defaultDebugPort; }
    List<String> debugJvmArgs() { return buildJvmArgs(); }
    Map<String, String> debugSystemProperties() { return buildSystemProperties(); }
    List<String> debugAppArgs() { return splitArgs(appArgs); }
}
