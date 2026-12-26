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

import io.vidocq.runtime.core.LayerSplit;
import io.vidocq.runtime.core.ReloadRequest;
import io.vidocq.runtime.devservices.host.ApplicationClasspath;
import io.vidocq.runtime.devservices.host.ApplicationFiles;
import io.vidocq.runtime.devservices.host.DevServicesException;
import io.vidocq.runtime.devservices.host.DevServicesFlag;
import io.vidocq.runtime.devservices.host.DevServicesSession;
import io.vidocq.runtime.devservices.host.StateFile;
import io.vidocq.runtime.maven.AnnotatedMainClass;
import io.vidocq.runtime.maven.ApplicationLaunch;
import io.vidocq.runtime.maven.CompilerOutput;
import io.vidocq.runtime.maven.ConsoleColors;
import io.vidocq.runtime.maven.JdwpAgent;
import io.vidocq.runtime.maven.VidocqRunMojo;
import io.vidocq.runtime.maven.dev.TestResults.Trigger;
import io.vidocq.runtime.maven.PomProject;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuilder;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResolutionException;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.aether.util.filter.DependencyFilterUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Vidocq dev mode — implementation of milestone <b>M1</b> from
 * {@code DEBUGMODE.md}, "Approach A: fast process-restart".
 *
 * <p>Workflow:
 * <ol>
 *   <li>Compose the same module-path the production launcher uses
 *       (target/classes + every runtime/compile artifact).</li>
 *   <li>Fork a child JVM with {@code -Dvidocq.profile=dev} and inherited I/O.</li>
 *   <li>Watch {@code src/main/{java,resources}} for changes.</li>
 *   <li>With continuous testing (#122), watch {@code src/test/{java,resources}} too and run the tests after every
 *       reload, or alone after a test-only change; see {@link ContinuousTesting}.</li>
 *   <li>We have a relevant change (debounced 250 ms by default), shell out
 *       {@code mvn process-classes}; on success, gracefully stop the child JVM
 *       and respawn it.</li>
 *   <li>A recompile after which {@code pom.xml} resolves to other dependencies, as after {@code vidocq extension add},
 *       restarts the whole session on them: the module path, the dev tools, the dev services and the child
 *       (Vidocq/vidocq#799, see {@link PomChange}).</li>
 * </ol>
 *
 * <p>The Mojo is <b>blocking</b> — it keeps the terminal until the user hits
 * Ctrl+C, at which point a JVM shutdown hook kills the child cleanly. No state
 * survives a reload: every cycle is a "miniature production", which is why
 * Approach A honors Java Modules strict + static codegen with zero risk of class-loader
 * leaks.</p>
 *
 * <p><b>Not for use against TCK runners</b> ({@code cassini-tck}, {@code foy-tck}, …)
 * — those are detached Model 4.0.0 POMs and would not resolve the plugin.</p>
 */
@SuppressWarnings("java:S1874") // requiresDirectInvocation is deprecated: it says what the hand-written descriptor does
@Mojo(name = "dev",
        defaultPhase = LifecyclePhase.NONE,
        requiresDependencyResolution = ResolutionScope.RUNTIME,
        requiresDirectInvocation = true,
        threadSafe = false)
public class VidocqDevMojo extends AbstractMojo {

    /**
     * Prefix of the markers that say which dev service provided a key the child sees:
     * {@code vidocq.dev.provided.<key>=<provider id>}.
     */
    static final String DEV_PROVIDED_PREFIX = DevServicesSession.PROVIDED_PREFIX;

    /** The continuous-testing switch, in every source. */
    static final String CONTINUOUS_TESTING_KEY = "vidocq.dev.continuousTesting";

    /** What starts each line about the tests, those of their own dev services included (BUG-20261114-08). */
    private static final String TESTS_PREFIX = "Tests: ";

    private static final String RUNTIME_SCOPE = "runtime";

    /** How long the tests of a main change wait for the hot reload to answer. */
    static final Duration RELOAD_ACK_TIMEOUT = Duration.ofMinutes(2);

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    /** The Maven session, for the {@code -Dvidocq.*} properties forwarded to the application. */
    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession session;

    /**
     * Java module containing the main class. Required — Vidocq apps are
     * always launched on the module path, never the class path.
     */
    @Parameter(property = "vidocq.mainModule")
    private String mainModule;

    /**
     * Fully-qualified main class. Optional: when omitted, the child JVM links
     * on the {@code ModuleMainClass} attribute baked into the app's
     * {@code module-info.class}.
     */
    @Parameter(property = "vidocq.mainClass")
    private String mainClass;

    /** Directories to watch, relative to the project base dir. */
    @Parameter(property = "vidocq.dev.watchDirs",
            defaultValue = "src/main/java,src/main/resources")
    private String watchDirs;

    /**
     * Test directories to watch, relative to the project base dir: a change there runs the tests again, without an
     * application reload. Only with continuous testing.
     */
    @Parameter(property = "vidocq.dev.testWatchDirs", defaultValue = "src/test/java,src/test/resources")
    private String testWatchDirs;

    /**
     * Continuous testing (#122): {@code true} runs the application's tests at start and after every reload, results
     * in the dev console's {@code tests} panel; {@code paused} (#798) waits for {@code r} or the panel's
     * <i>Run all tests</i>, then does the same; {@code false} turns it off. Unset by default, so that {@code
     * vidocq.dev.continuousTesting} in the application's files is read; then {@code paused} when {@code
     * src/test/java} exists. A {@code String}: for a {@code Boolean}, Maven would turn {@code paused} into
     * {@code false}. See {@link #continuousTestingMode}.
     */
    @Parameter(property = "vidocq.dev.continuousTesting")
    private String continuousTesting;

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
     * Grace period given to the child JVM after {@link Process#destroy()}
     * before {@link Process#destroyForcibly()} fires. Five seconds is plenty
     * for the screed drain in dev — production keeps the 30 s default.
     */
    @Parameter(property = "vidocq.dev.gracePeriodMillis", defaultValue = "5000")
    private long gracePeriodMillis;

    /** Extra JVM args passed verbatim to the child (split on whitespace). */
    @Parameter(property = "vidocq.dev.jvmArgs", defaultValue = "")
    private String extraJvmArgs;

    /**
     * Extra {@code -Dkey=value} system properties for the child. Format is the
     * usual comma-separated {@code key=value,key2=value2}. Comes <i>in addition</i>
     * to {@code vidocq.profile=dev} which is always set.
     */
    @Parameter(property = "vidocq.dev.systemProperties", defaultValue = "")
    private String extraSystemProperties;

    /**
     * Serve the application over HTTPS too, on a self-signed certificate for {@code localhost} the goal generates
     * into {@code target/vidocq-dev/tls} and hands to the application as {@code vidocq.tls.cert} and
     * {@code vidocq.tls.key} ({@link DevHttps}). Of the dev mode alone: no other goal, and no packaged application,
     * generates a certificate.
     */
    @Parameter(property = "vidocq.dev.httpsSelfSigned", defaultValue = "false")
    private boolean httpsSelfSigned;

    /** Profile string injected as {@code -Dvidocq.profile=…} in the child. */
    @Parameter(property = "vidocq.profile", defaultValue = "dev")
    private String profile;

    /**
     * Open a JDWP debug agent on the child JVM. On by default in dev mode — attach a remote
     * debugger (e.g. IntelliJ "Remote JVM Debug") to {@link #debugHost}:{@link #debugPort}. JDWP has no
     * authentication: on the loopback interface, every account of the machine can attach and run code as the
     * developer, which the announcement of the agent says. Disable with {@code -Dvidocq.dev.debug=false}.
     */
    @Parameter(property = DEBUG_KEY, defaultValue = "true")
    private boolean debug;

    /** The property that turns the debug agent off, named by its announcement. */
    static final String DEBUG_KEY = "vidocq.dev.debug";

    /** The debug port property, named by the warning of a busy default port and by the failure of a busy set one. */
    static final String DEBUG_PORT_KEY = "vidocq.dev.debugPort";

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
    @Parameter(property = "vidocq.dev.debugHost", defaultValue = JdwpAgent.DEFAULT_HOST)
    private String debugHost;

    /**
     * Suspend the child JVM until a debugger attaches ({@code suspend=y}) — useful to debug boot
     * itself. Default {@code false}: the app starts immediately and you attach whenever.
     */
    @Parameter(property = "vidocq.dev.debugSuspend", defaultValue = "false")
    private boolean debugSuspend;

    /**
     * Provision dev-mode services (Postgres, Keycloak, …) discovered via the {@code DevService}
     * SPI from this plugin's {@code <dependencies>}. Disable with {@code -Dvidocq.dev.devServices=false}, or with
     * {@code vidocq.dev.devServices=false} in the application's own files. Unset by default, so that the files are
     * read when neither {@code -D} nor the goal's configuration gives a value; see {@link #devServicesEnabled}.
     */
    @Parameter(property = "vidocq.dev.devServices")
    private Boolean devServices;

    /**
     * Universal-loader mode (default): the application's classes stay off the module
     * path and boot inside a child module layer defined by the Vauban class loader —
     * classes are woven at definition, no instrumentation agent. Set to {@code false}
     * to restore the legacy everything-on-the-module-path launch, without an application layer: the child gets
     * {@code -Dvidocq.app.layer.off=true}, which a {@code Vidocq.run} trampoline honours.
     */
    @Parameter(defaultValue = "true", property = "vidocq.dev.layer")
    private boolean layerMode;

    /**
     * {@code classes}: the application layer holds the project's classes, its dependencies stay on the module path.
     * {@code all}: it holds every dependency outside the runtime's closure too (Vidocq/vidocq#247); needs
     * {@link #layerMode}.
     */
    @Parameter(property = "vidocq.app.layer")
    private String appLayer;

    /** Comma-separated patterns ({@code module} or {@code groupId:artifactId}) kept in the parent layer under {@code all}. */
    @Parameter(property = "vidocq.app.layer.keep")
    private String appLayerKeep;

    /**
     * In-JVM hot reload (default, requires {@link #layerMode}): after a successful
     * recompile the child JVM is signalled (reload file touch) and re-creates its
     * application module layer in place — no process respawn, warm JIT, debugger and
     * dev services survive. Set to {@code false} to restore the stop-and-respawn cycle.
     */
    @Parameter(defaultValue = "true", property = "vidocq.dev.hotReload")
    private boolean hotReload;

    @Parameter(defaultValue = "${project.build.outputDirectory}", readonly = true)
    private File classesDir;

    @Parameter(defaultValue = "${project.basedir}", readonly = true)
    private File baseDir;

    @Parameter(defaultValue = "${project.build.directory}", readonly = true)
    private File buildDir;

    /** This plugin's own resolved dependencies, keyed {@code groupId:artifactId} — {@link DevServicesExtensionJar}
     *  looks the dev services extension jar up here to add it to the child's module path. */
    @Parameter(defaultValue = "${plugin.artifactMap}", readonly = true)
    private Map<String, Artifact> pluginArtifactMap;

    /** Aether repository session, for {@link #resolveRuntime}'s resolution of each companion (Vidocq/vidocq#143). */
    @Parameter(defaultValue = "${repositorySystemSession}", readonly = true, required = true)
    private RepositorySystemSession repoSession;

    /** The project's own remote repositories, for {@link #resolveRuntime}. */
    @Parameter(defaultValue = "${project.remoteProjectRepositories}", readonly = true)
    private List<RemoteRepository> remoteRepos;

    /** The project's plugin repositories: the dev console is looked for there too (#148). */
    @Parameter(defaultValue = "${project.remotePluginRepositories}", readonly = true)
    private List<RemoteRepository> pluginRepos;

    @SuppressWarnings("java:S6813") // Maven fills the fields of a mojo, its parameters too
    @javax.inject.Inject
    private RepositorySystem repoSystem;

    /**
     * Reads {@code pom.xml} again when it changed during the session, its dependencies resolved (#799). Set by the
     * {@code requirements} of the hand-written plugin descriptor, which {@code @Component} says too: it has class
     * retention and Maven reads only the descriptor.
     */
    @SuppressWarnings("java:S1874") // deprecated for @Inject, whose runtime retention could change the injection
    @Component
    private ProjectBuilder projectBuilder;

    /**
     * This plugin's own version: the dev console and its SPI are resolved at the application's Vidocq runtime version
     * ({@link DevConsoleJars#runtimeVersion}, #148), this one only when the application has no Chappe extension to
     * read it from, and a warning names both when they differ. Those artifacts are never a
     * {@code vidocq-runtime-maven-plugin} dependency (see the note in this module's {@code pom.xml}).
     */
    @Parameter(defaultValue = "${plugin.version}", readonly = true, required = true)
    private String pluginVersion;

    /**
     * Redefines the application's classes in place when a change touches method bodies only: the child starts with
     * the {@code vidocq-runtime-dev-agent} agent (hot swap design §1). {@code false}: no agent, every change swaps the
     * application layer, and the breakpoints of a debugger keep working.
     */
    @Parameter(property = "vidocq.dev.hotSwap", defaultValue = "true")
    private boolean hotSwapEnabled = true;

    /**
     * Moves the HTTP sessions to the new application layer of a swap, unless a change would restore them wrong
     * (session handover design §1). {@code false}: every swap starts the application with no session, as a restart.
     */
    @Parameter(property = "vidocq.dev.keepSessions", defaultValue = "true")
    private boolean keepSessions = true;

    /**
     * Loads every class of the application's directories as soon as the child installs the application layer, so
     * that none is missing from the output when the application first uses it: the compiler plugin removes the
     * classes it created while it compiles the module again, and leaves them out while the sources do not compile
     * (BUG-20261117-09). Needs {@link #hotReload}. {@code false}: each class is read from the output when it is
     * first used.
     */
    @Parameter(property = "vidocq.dev.preloadClasses", defaultValue = "true")
    private boolean preloadClasses = true;

    /** The port of an unset {@link #debugPort}: {@link JdwpAgent#DEFAULT_PORT}, another one in the unit tests only. */
    private int defaultDebugPort = JdwpAgent.DEFAULT_PORT;

    /** The agent {@link #checkDebugPort} settled on, {@code null} before it ran or without an agent. */
    private JdwpAgent checkedAgent;

    /** The classification of each recompile (design §2); {@code null}: today's reload, every change swaps. */
    private HotSwapSession hotSwap;

    /** The stamp of the last request of {@link #hotSwap} not acknowledged yet. */
    private OptionalLong pendingStamp = OptionalLong.empty();

    /** The main sources saved while a recompile ran, which the next recompile compiles (BUG-20261117-03). */
    private SavedWhileCompiling savedWhileCompiling;

    /**
     * When the start of this session began: the start of Maven for the first one, the start of the recompile that
     * restarted it for a later one (#799). What was saved since then, no watcher saw. {@code null} without a Maven
     * session, as in a unit test.
     */
    private FileTime sessionStarted;

    /** The pom of this session; {@code null} without a pom file, as in a unit test (#799). */
    private PomChange pomChange;

    /** Set by a recompile after which the session restarts on other dependencies: the project to restart on (#799). */
    private MavenProject restart;

    /** When the recompile that set {@link #restart} began: what was saved since, the new start compiles. */
    private FileTime restartSince;

    /** The keys typed in the console, read once for the goal, sent to the running session's tests (#799). */
    private final Predicate<Consumer<Trigger>> devKeys = ContinuousTesting.devKeys();

    /** Whether the tests of the previous session had started: a restart does not pause them again (#799). */
    private boolean testsStarted;

    @Override
    public void execute() throws MojoExecutionException {
        if (PomProject.skipped(project, "dev", getLog())) {
            return;
        }
        checkDebugPort();
        sessionStarted = mavenStarted();
        boolean first = true;
        while (true) {
            MavenProject next = startSession(first);
            if (next == null) {
                return;
            }
            project = next;
            sessionStarted = restartSince;
            first = false;
        }
    }

    /**
     * One session: builds the launch from the project's dependencies, starts the child and reloads it until Ctrl+C or
     * a change of the dependencies.
     *
     * @param first whether this is the first session of the goal: a later one starts from the recompile that ended
     *              the previous one, and has nothing to build first
     * @return the project to start the next session on, {@code null} when the goal ends
     */
    private MavenProject startSession(boolean first) throws MojoExecutionException {
        hotSwap = null;
        pendingStamp = OptionalLong.empty();
        restart = null;
        LayerSplit.Mode mode = layerSplitMode();
        PomProject.requireMainModule(mainModule, "dev");
        Path projectDir = baseDir.toPath();
        List<Path> watch = parseDirs(projectDir, watchDirs);
        if (first) {
            ensureCompiled(projectDir, watch);
        }
        pomChange = project.getFile() == null ? null
                : PomChange.of(project, projectBuilder, session.getProjectBuildingRequest());
        mainClass = AnnotatedMainClass.resolve(mainClass, classesDir, getLog()::info);
        ApplicationLaunch.Layered layered = buildLaunch(mode);
        mode = layered.mode();
        List<Path> modulePath = layered.modulePath();
        Map<String, String> sysProps = buildSystemProperties();
        if (httpsSelfSigned) {
            getLog().info(DevHttps.selfSigned(sysProps, buildDir.toPath()));
        }
        if (mode == LayerSplit.Mode.ALL) {
            logLayerSplit(layered, sysProps);
        } else {
            // classes, asked for or fallen back to: a runtime that finds the mode unset takes the default, all.
            sysProps.putAll(ApplicationLaunch.layerProperties(mode, Map.of()));
        }
        List<String> jvmArgs = buildJvmArgs();

        // In-JVM hot reload: the child watches this file's mtime and swaps its
        // application layer when we touch it (after a successful recompile).
        boolean inJvmReload = layerMode && hotReload;
        Path reloadFile = buildDir.toPath().resolve(".vidocq-dev-reload");
        AgentChoice agent = agentChoice(layerMode, hotReload, hotSwapEnabled,
                coreVersion(project.getArtifacts(), pluginVersion), this::resolveAgent);
        agent.offLine(inJvmReload).ifPresent(getLog()::info);
        if (inJvmReload) {
            createReloadSignal(reloadFile, sysProps);
            preloadProperty(preloadClasses, sysProps);
            hotSwap = HotSwapSession.open(classRoots(layered.appPath()),
                    projectSourceRoots(project.getCompileSourceRoots(), buildDirPath()),
                    dependencyJars(modulePath, layered.appPath()),
                    agent.jar() != null ? null : "class redefinition is off: " + agent.off(), keepSessions,
                    getLog()::info, getLog()::warn)
                    .orElse(null);
        }
        addAgent(agent, modulePath, jvmArgs);
        jvmArgs = withPatchModuleArgs(jvmArgs);
        logStartup(watch, modulePath);

        // devToolsOnPath: the keys of the jars added below, beyond the project's own, shared by the dev services, the
        // console and the companions so that none of them puts a module on the path twice (the dev services and the
        // console both need the SPI).
        Set<String> devToolsOnPath = new HashSet<>();
        Function<String, Optional<String>> applicationFiles = ApplicationFiles.of(classesDir.toPath(), sysProps, projectDir);
        DevServices devs = devServicesEnabled(applicationFiles)
                ? openDevServices(projectDir, sysProps, applicationFiles, layered, devToolsOnPath)
                : DevServices.OFF;

        // Dev tools (Vidocq/vidocq#143): the console, then each extension's -dev companion, on the child's module
        // path, or in the application layer for a companion that reads the application's framework. No binary ever
        // contains them.
        List<Path> appPath = new ArrayList<>(layered.appPath());
        addDevTools(devTools(project.getArtifacts(), this::resolveDevConsole, this::resolveRuntime,
                getLog()::warn, getLog()::info, devToolsOnPath), layerMode, modulePath, appPath);

        Testing testing = startContinuousTesting(projectDir, sysProps, applicationFiles, devs);
        // A library that fails to reach an application package by reflection at run time: the application names the
        // package in this file, and the line is written to module-info.java (BUG-20261031-15).
        Path opensFile = buildDir.toPath().resolve(OpensRequestFile.FILE_NAME).toAbsolutePath();
        sysProps.put(OpensRequestFile.PROPERTY, opensFile.toString());
        ChildLaunch launch = new ChildLaunch(modulePath, appPath, jvmArgs, sysProps, projectDir);
        try (var _ = OpensRequestFile.poll(opensFile, moduleInfoSource(), getLog()::info,
                getLog()::warn)) {
            runSession(launch, watch, testing, devs.session(), reloadFile, inJvmReload);
        } catch (IOException e) {
            throw new MojoExecutionException("Cannot watch " + opensFile, e);
        }
        return Thread.currentThread().isInterrupted() ? null : restart;
    }

    /** The application's {@code module-info.java}, among the compile source roots; {@code null} when it has none. */
    private Path moduleInfoSource() {
        return project.getCompileSourceRoots().stream().map(root -> Path.of(root, "module-info.java"))
                .filter(Files::isRegularFile).findFirst().orElse(null);
    }

    /** {@code vidocq.app.layer}, checked against {@code vidocq.dev.layer}. */
    private LayerSplit.Mode layerSplitMode() throws MojoExecutionException {
        return ApplicationLaunch.effectiveMode(appLayer, layerMode, "vidocq.dev.layer", getLog()::warn);
    }

    /**
     * Builds the project when nobody did, when it changed since its last build, and again when an IDE compiled it
     * without the annotation processors.
     */
    private void ensureCompiled(Path projectDir, List<Path> watch) throws MojoExecutionException {
        // Nobody built the project (right after "mvn clean", or a first build that did not compile): build it, and
        // while it does not compile, wait for the next change of the sources, as a failed reload does
        // (BUG-20261030-12).
        CompilerOutput.ensureBuilt(classesDir.toPath(), new RecompileRunner(projectDir)::run, getLog()::warn,
                () -> awaitSourceChange(watch));
        // A bare vidocq:dev runs no phase of the lifecycle: what changed while it did not run is built first
        // (BUG-20261117-07).
        new ChangedWhileStopped(watch, projectSourceRoots(project.getCompileSourceRoots(), buildDirPath()),
                classesDir.toPath(), buildDirPath(), mavenStarted(), getLog()::info, getLog()::warn)
                .build(new RecompileRunner(projectDir)::run, () -> awaitSourceChange(watch));
        // An IDE build may have compiled target/classes without the annotation processors (Vidocq/vidocq#237).
        CompilerOutput.ensureComplete(buildDirPath(), classesDir.toPath(), new RecompileRunner(projectDir)::run,
                getLog()::warn);
    }

    /** When the Maven of this goal started; {@code null} without a Maven session, as in a unit test. */
    private FileTime mavenStarted() {
        return session == null ? null : FileTime.from(session.getStartTime().toInstant());
    }

    /** Blocks until a file of {@code watch} changes; {@code false} when the directories cannot be watched. */
    private boolean awaitSourceChange(List<Path> watch) throws InterruptedException {
        try (SourceWatcher watcher = SourceWatcher.on(watch, List.of(), Duration.ofMillis(debounceMillis),
                Duration.ofMillis(watchPollMillis))) {
            return watcher.awaitChange();
        } catch (IOException e) {
            getLog().warn("Cannot watch " + watch + ": " + e.getMessage());
            return false;
        }
    }

    /** Under {@code vidocq.app.layer=all}: logs the split and hands the pinned modules to the child. */
    private void logLayerSplit(ApplicationLaunch.Layered layered, Map<String, String> sysProps) {
        getLog().info(ApplicationLaunch.layerSummary(layered.appPath().size() - 1, layered.pinned().size()));
        layered.pinned().forEach((m, why) -> getLog().info("  parent layer: " + m + " (" + why + ")"));
        sysProps.putAll(ApplicationLaunch.layerProperties(layered.pinned()));
    }

    /**
     * Tells the child to leave each class to its first use when {@code vidocq.dev.preloadClasses} is {@code false}
     * (BUG-20261117-09). The {@code vidocq.dev.} keys of the command line are the build's and are not forwarded, so
     * the child would not see it otherwise.
     */
    static void preloadProperty(boolean preloadClasses, Map<String, String> sysProps) {
        if (!preloadClasses) {
            sysProps.put("vidocq.dev.preloadClasses", "false");
        }
    }

    /** Writes the reload signal file the child watches, and tells the child where it is. */
    private static void createReloadSignal(Path reloadFile, Map<String, String> sysProps)
            throws MojoExecutionException {
        try {
            Files.createDirectories(reloadFile.getParent());
            Files.writeString(reloadFile, "0\n");
        } catch (IOException e) {
            throw new MojoExecutionException("Cannot create the reload signal file "
                    + reloadFile, e);
        }
        sysProps.put("vidocq.dev.reload.file", reloadFile.toString());
    }

    /**
     * The dev module path uses the original dependency jars: re-attach the classes that vidocq:generate parked for
     * scanned dependencies (target/vidocq-patches) to their owning module, exactly like the packaging goals do by
     * enrichment.
     */
    private List<String> withPatchModuleArgs(List<String> jvmArgs) throws MojoExecutionException {
        try {
            List<String> patchArgs = ApplicationLaunch.patchModuleArgs(project, buildDirPath());
            if (patchArgs.isEmpty()) {
                return jvmArgs;
            }
            List<String> args = new ArrayList<>(jvmArgs);
            args.addAll(patchArgs);
            getLog().info(patchArgs.size() / 2
                    + " --patch-module option(s) added for generated classes");
            return args;
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to compute --patch-module options", e);
        }
    }

    private void logStartup(List<Path> watch, List<Path> modulePath) {
        getLog().info("Vidocq dev — main module : " + mainModule
                + (mainClass != null && !mainClass.isBlank() ? ("/" + mainClass) : ""));
        if (layerMode) {
            getLog().info("Universal-loader mode: app classes boot in a Vauban-defined"
                    + " module layer (-Dvidocq.dev.layer=false for the legacy launch)");
        }
        getLog().info("Watching: " + watch);
        getLog().info("Module path entries: " + modulePath.size());
        logDebugAgent();
    }

    /**
     * The dev services of a session: the application's, and how the tests open their own at their first run
     * (BUG-20261114-08). Both {@code null} when dev services are off.
     */
    private record DevServices(DevServicesSession session, DevTestServices.Opener tests) {

        static final DevServices OFF = new DevServices(null, null);
    }

    /**
     * Provisions dev-mode services (Postgres, Keycloak, …) ONCE, before the first fork. Their connection coordinates
     * are folded into the child's system properties; an explicit -D or a vidocq.dev.systemProperties entry always wins
     * (putIfAbsent), and each key the child does get from a provider is marked vidocq.dev.provided.<key>=<id>. The
     * containers live for the whole session — source reloads respawn the child but never touch them. The tests' own
     * session opens later, from the same explicit values and the same application ({@link #testSessionOpener}).
     */
    private DevServices openDevServices(Path projectDir, Map<String, String> sysProps,
            Function<String, Optional<String>> applicationFiles, ApplicationLaunch.Layered layered,
            Set<String> devToolsOnPath) throws MojoExecutionException {
        // Resolved before open(): a missing extension/devconsole-spi jar must abort before any
        // container is started, never leave a running session with nothing left to close it.
        List<Path> extensionJars = DevServicesExtensionJar.resolve(pluginArtifactMap, project.getArtifacts(),
                devToolsOnPath);
        // What the child will see, taken before the dev services extension and the dev tools join the module
        // path (spec 2026-09-29-devservice-postgres-kind §5).
        ApplicationClasspath classpath =
                new ApplicationClasspath(ApplicationLaunch.classpathOf(
                        java.util.stream.Stream.concat(layered.modulePath().stream(), layered.appPath().stream())
                                .toList(),
                        classesDir.toPath()));
        Function<String, Optional<String>> applicationValues =
                ApplicationFiles.allOf(classesDir.toPath(), projectDir.resolve("src/main/resources"), sysProps, projectDir);
        // Taken before the dev session's keys join sysProps: they are the application's, never the tests'.
        DevTestServices.Opener tests = testSessionOpener(projectDir, sysProps, applicationFiles, applicationValues,
                classpath::contains, new MavenSystemLogger(getLog(), TESTS_PREFIX));
        DevServicesSession devs;
        try {
            devs = DevServicesSession.open("vidocq:dev", projectDir, sysProps, applicationFiles, applicationValues,
                    classpath::contains, new MavenSystemLogger(getLog()));
        } catch (DevServicesException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
        foldDevServiceProperties(sysProps, devs.injected(), devs.providers());
        sysProps.putIfAbsent(StateFile.PROPERTY, devs.stateFile().toAbsolutePath().toString());
        layered.modulePath().addAll(extensionJars);
        return new DevServices(devs, tests);
    }

    /**
     * How the tests open their own dev services (BUG-20261114-08): host {@link DevServicesSession#DEV_TESTS_HOST},
     * whose providers reuse no container and pin no host port, from what the dev session starts from — a copy of the
     * explicit values taken now, so that a datasource URL the user set opts the tests' container out too, and the same
     * application files and class path.
     */
    // package-private for the unit test.
    static DevTestServices.Opener testSessionOpener(Path projectDir, Map<String, String> explicit,
            Function<String, Optional<String>> applicationFiles, Function<String, Optional<String>> applicationValues,
            Predicate<String> classpath, System.Logger log) {
        Map<String, String> seed = new LinkedHashMap<>(explicit);
        return () -> DevServicesSession.open(DevServicesSession.DEV_TESTS_HOST, projectDir, seed, applicationFiles,
                applicationValues, classpath, log);
    }

    /**
     * Continuous testing of a session: the run worker and the request polling, both {@code null} when off, and the
     * test directories to watch.
     */
    private record Testing(ContinuousTesting testing, TestRequestFile requests, List<Path> watch) {}

    /**
     * Continuous testing (#122): the test directories are watched too, the child's dev console learns where the
     * results are, and the runs get dev services of their own ({@link #testServices}).
     */
    private Testing startContinuousTesting(Path projectDir, Map<String, String> sysProps,
            Function<String, Optional<String>> applicationFiles, DevServices devs)
            throws MojoExecutionException {
        ContinuousTesting.Mode mode = continuousTestingMode(projectDir, applicationFiles);
        if (!mode.watches()) {
            return new Testing(null, null, List.of());
        }
        List<Path> testWatch = parseDirs(projectDir, testWatchDirs);
        Path results = buildDirPath().resolve(TestResultsFile.FILE_NAME);
        sysProps.put(TestResultsFile.PROPERTY, results.toAbsolutePath().toString());
        SecretsRoute.overrides(project).forEach(warning -> getLog().warn(TESTS_PREFIX + warning));
        ContinuousTesting started = ContinuousTesting.forProject(projectDir, buildDirPath(),
                TestServices.routed(testServices(devs.session(), devs.tests(), getLog()::info, getLog()::warn),
                        SecretsRoute.of(project, getLog()::warn)), testOutputs(),
                result -> TestSummaryPrinter.lines(result, false, false).forEach(getLog()::info), getLog()::info,
                getLog()::warn);
        if (mode == ContinuousTesting.Mode.PAUSED && !testsStarted) {
            started.pause();
            forgetEarlierResults(results);
        }
        Consumer<Trigger> request = trigger -> {
            String outcome = started.request(trigger);
            if (!ContinuousTesting.QUEUED.equals(outcome)) {
                getLog().info(TESTS_PREFIX + outcome);
            }
        };
        TestRequestFile requests;
        try {
            requests = TestRequestFile.poll(results.resolveSibling(TestRequestFile.FILE_NAME), request,
                    getLog()::warn);
        } catch (IOException e) {
            started.close();
            closeDevServices(devs.session());
            throw new MojoExecutionException("Cannot watch the test request file", e);
        }
        boolean keys = devKeys.test(request);
        getLog().info(mode == ContinuousTesting.Mode.PAUSED ? pausedLine(keys)
                : "Continuous testing: on, watching " + testWatch
                        + " (-D" + CONTINUOUS_TESTING_KEY + "=false to turn it off)");
        return new Testing(started, requests, testWatch);
    }

    /**
     * The one line that says the tests wait (#798), and how to start them: the keys only when a console reads them.
     */
    // package-private for the unit test.
    static String pausedLine(boolean keys) {
        return "Continuous testing: paused. "
                + (keys ? "Type r then Enter, or use Run all tests in the dev console's tests panel, to start it"
                        : "Use Run all tests in the dev console's tests panel to start it")
                + " (-D" + CONTINUOUS_TESTING_KEY + "=true starts it at once)";
    }

    /**
     * Deletes the results an earlier session left (#798): paused, no run writes the file before a request, and the
     * dev console's panel would show them as this session's.
     */
    private void forgetEarlierResults(Path results) {
        try {
            Files.deleteIfExists(results);
        } catch (IOException e) {
            getLog().warn(TESTS_PREFIX + "cannot delete the results of an earlier session, " + results + ": "
                    + e.getMessage());
        }
    }


    /**
     * The dev services of the test runs (BUG-20261114-08). A test that empties a table must not empty the
     * application's: when the dev session handed its application keys, the tests get a session of their own, opened
     * by {@code opener} at their first run, kept for every later one, and closed with continuous testing. Otherwise
     * — dev services off, or none started — they get none, as the application: every run then gets {@code
     * vidocq.dev.devServices=false} alone.
     */
    // package-private for the unit test.
    static TestServices testServices(DevServicesSession devs, DevTestServices.Opener opener, Consumer<String> info,
            Consumer<String> warn) {
        if (devs == null || devs.injected().isEmpty()) {
            return TestServices.fixed(Map.of());
        }
        return new DevTestServices(opener, info, warn);
    }

    /**
     * Starts the child, then reloads it on every source change until the watcher closes, Ctrl+C, or a recompile after
     * which the dependencies changed ({@link #restart}).
     */
    private void runSession(ChildLaunch launch, List<Path> watch, Testing testing, DevServicesSession devs,
            Path reloadFile, boolean inJvmReload) throws MojoExecutionException {
        // The atomic reference lets the shutdown hook (running on a separate
        // thread) see the latest spawned child, no matter how many reload
        // cycles we have been through.
        AtomicReference<ChildJvm> currentChild = new AtomicReference<>();
        Thread hook = shutdownHook(Thread.currentThread(), testing, currentChild, devs);
        Runtime.getRuntime().addShutdownHook(hook);

        RecompileRunner recompile = new RecompileRunner(launch.projectDir());
        savedWhileCompiling = new SavedWhileCompiling(
                projectSourceRoots(project.getCompileSourceRoots(), buildDirPath()), classesDir.toPath(),
                "recompile", getLog()::info, getLog()::warn);
        List<Path> pom = project.getFile() == null ? List.of() : List.of(project.getFile().toPath());
        try (SourceWatcher watcher = SourceWatcher.on(watch, testing.watch(), pom, Duration.ofMillis(debounceMillis),
                Duration.ofMillis(watchPollMillis))) {
            if (!compiledWhatWasSavedWhileStarting(watch, recompile, watcher)) {
                return; // watcher closed
            }
            ChildJvm child = newChild(launch);
            long pid = child.start();
            currentChild.set(child);
            watchChild(child, Thread.currentThread());
            getLog().info("Child JVM started, pid=" + pid + ". Listening for changes (Ctrl+C to stop).");
            startFirstTestRun(testing.testing(), child, reloadFile, inJvmReload);

            // A restart, once the dependencies changed, ends the loop too: endSession stops everything, execute starts
            // again.
            while (!Thread.currentThread().isInterrupted() && restart == null) {
                SourceWatcher.Change change = watcher.awaitChanges();
                if (change == null) {
                    break; // watcher closed
                }
                onChange(change, testing.testing(),
                        () -> recompileAndReload(recompile, launch, currentChild, reloadFile, inJvmReload));
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            getLog().info("Dev mode interrupted — shutting down.");
        } catch (IOException e) {
            throw new MojoExecutionException("Dev mode initialisation failed", e);
        } finally {
            endSession(testing, currentChild, devs, hook);
        }
    }

    /**
     * Compiles what was saved since Maven started, which no watcher saw, before the application starts
     * (BUG-20261117-05). The watcher is there by now: a later save is its own.
     *
     * @return {@code false} when the watch ended while the saves did not compile: there is no application to start
     */
    private boolean compiledWhatWasSavedWhileStarting(List<Path> watch, RecompileRunner recompile,
            SourceWatcher watcher) throws InterruptedException {
        FileTime started = sessionStarted;
        if (started == null) {
            return true; // no Maven run, hence no start to save during: a unit test
        }
        SavedWhileStarting starting = new SavedWhileStarting(watch, started, getLog()::info, getLog()::warn);
        return compileBeforeTheStart(starting, savedWhileCompiling, recompile, watcher::awaitChange, hotSwap);
    }

    /**
     * Compiles the saves of the start, then tells the hot swap session, opened on the output of the first build,
     * that the child loads the output this compile left.
     *
     * @param hotSwap the hot swap session; {@code null} without one
     * @return {@code false} when the watch ended while the saves did not compile
     */
    static boolean compileBeforeTheStart(SavedWhileStarting starting, SavedWhileCompiling saved,
            RecompileRunner recompile, CompilerOutput.AwaitChange change, HotSwapSession hotSwap)
            throws InterruptedException {
        SavedWhileStarting.Outcome outcome = starting.compile(saved, recompile, change);
        if (outcome == SavedWhileStarting.Outcome.COMPILED && hotSwap != null) {
            hotSwap.compiledAgainBeforeTheStart();
        }
        return outcome != SavedWhileStarting.Outcome.WATCH_ENDED;
    }

    /** What Ctrl+C runs: stops the source loop, the tests and their dev services, the child, then the dev services. */
    private Thread shutdownHook(Thread mainThread, Testing testing, AtomicReference<ChildJvm> currentChild,
            DevServicesSession devs) {
        return new Thread(() -> {
            mainThread.interrupt();
            closeTesting(testing.testing(), testing.requests());
            ChildJvm c = currentChild.get();
            if (c != null) {
                try {
                    c.stop(Duration.ofMillis(gracePeriodMillis));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            closeDevServices(devs);
        }, "vidocq-dev-shutdown");
    }

    /**
     * The exit codes of a JVM ended by SIGINT and SIGTERM: Ctrl+C reaches the child too, which may end on it before
     * the host's shutdown hook marks the stop as its own. A stop, never a crash to warn about.
     */
    private static final int EXIT_ON_INTERRUPT = 130;
    private static final int EXIT_ON_TERMINATION = 143;

    /**
     * Ends the whole dev session when the application stops itself: {@code Vidocq.shutdown()} ends the child with exit
     * code 0, and the session must not wait for the next change to respawn it. A non-zero exit (a failed boot, a crash)
     * keeps the session waiting for a fix, and says so: the dev console stopped with the application, so a value
     * overridden there that failed the boot cannot be reset from it, and the next change starts a new JVM without it
     * (Vidocq/vidocq#1000). A stop the host asked for ({@link ChildJvm#stop}: a respawn, Ctrl+C) is never taken for the
     * application's own.
     */
    // package-private for the unit test.
    @SuppressWarnings("FutureReturnValueIgnored") // the chain only runs a callback when the child exits
    static void endSessionWhenTheApplicationStops(CompletableFuture<Integer> exit, BooleanSupplier stoppedByHost,
            Runnable endSession, Consumer<String> info, Consumer<String> warn) {
        exit.thenAccept(code -> {
            if (stoppedByHost.getAsBoolean()) {
                return;
            }
            if (code == 0) {
                info.accept("The application stopped itself — ending dev mode.");
                endSession.run();
            } else if (code != EXIT_ON_INTERRUPT && code != EXIT_ON_TERMINATION) {
                warn.accept("The application stopped with exit code " + code + ", and the dev console with it: the"
                        + " next change of the sources starts it again in a new JVM, without any value overridden"
                        + " in the dev console.");
            }
        });
    }

    private void watchChild(ChildJvm child, Thread sessionThread) {
        endSessionWhenTheApplicationStops(child.onExit(), child::stoppedByHost, sessionThread::interrupt,
                getLog()::info, getLog()::warn);
    }

    /** The first run, once the first boot completed (spec §7: the panel shows a result at once). */
    private void startFirstTestRun(ContinuousTesting testing, ChildJvm child, Path reloadFile, boolean inJvmReload)
            throws IOException {
        if (testing == null) {
            return;
        }
        testing.start();
        if (testing.paused()) {
            return; // #798: the first run waits for a request
        }
        testing.changed(Trigger.RUN_ALL, inJvmReload
                ? ReloadAck.gate(reloadFile, ReloadAck.stamp(reloadFile), RELOAD_ACK_TIMEOUT,
                        child::isAlive, getLog()::warn)
                : TestControl.ReadyGate.NOW);
    }

    /** Ends the session, whether the watcher closed or Ctrl+C: what the shutdown hook may already have done. */
    private void endSession(Testing testing, AtomicReference<ChildJvm> currentChild, DevServicesSession devs,
            Thread hook) {
        testsStarted = testing.testing() != null && !testing.testing().paused();
        closeTesting(testing.testing(), testing.requests());
        // The shutdown hook will have done it already on Ctrl+C, but if we
        // fell through because the watcher closed normally we still need to
        // tear the child down here.
        ChildJvm c = currentChild.getAndSet(null);
        if (c != null && c.isAlive()) {
            try {
                c.stop(Duration.ofMillis(gracePeriodMillis));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
        // Stop the dev-mode containers (idempotent — the hook may already have run on Ctrl+C).
        closeDevServices(devs);
        // Avoid IllegalStateException if the JVM is mid-shutdown.
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException _) {
            // shutdown already in progress
        }
    }

    /** What every child JVM of this session is started with. */
    private record ChildLaunch(List<Path> modulePath, List<Path> appPath, List<String> jvmArgs,
            Map<String, String> sysProps, Path projectDir) {}

    private ChildJvm newChild(ChildLaunch launch) {
        return ChildJvm.of(launch.modulePath(), launch.appPath(), mainModule, mainClass, launch.jvmArgs(),
                launch.sysProps(), launch.projectDir());
    }

    /** Recompiles and reloads the application: what the tests of this change wait for. */
    @FunctionalInterface
    interface Reload {

        /** @return the gate that opens once the application booted again, or empty when nothing was reloaded */
        Optional<TestControl.ReadyGate> run() throws IOException, InterruptedException;
    }

    /** Reads the stamp of the reload signal just written; {@link ReloadAck#stamp} in production. */
    @FunctionalInterface
    interface StampReader {
        long stamp(Path reloadFile) throws IOException;
    }

    /**
     * What one successful recompile writes to the reload file, and what the host line says of it.
     *
     * @param note the parenthesis of {@link #hostLine}: {@code in-JVM layer swap}, {@code layer swap: <reason>}
     */
    record Signal(String content, String note) {}

    /**
     * The signal of a successful recompile; empty when the compiled output did not change. Without a hot swap
     * session it is today's, byte for byte: the {@code nanoTime} alone, and every recompile reloads.
     *
     * @param session {@code null} when no dependency declares its start-time code
     */
    static Optional<Signal> signalFor(HotSwapSession session, long nanoTime) {
        if (session == null) {
            return Optional.of(new Signal(nanoTime + "\n", "in-JVM layer swap"));
        }
        return session.next().map(request -> signal(request, nanoTime));
    }

    static Signal signal(ReloadRequest request, long nanoTime) {
        return new Signal(request.format(nanoTime), switch (request) {
            case ReloadRequest.Swap swap -> "layer swap: " + swap.reason();
            case ReloadRequest.Redefine redefine -> {
                int classes = redefine.methodsByClass().size();
                yield "class redefinition: " + classes + (classes == 1 ? " class" : " classes");
            }
        });
    }

    static String hostLine(long millis, Signal signal) {
        return "Hot reload signalled after " + millis + " ms (" + signal.note() + ").";
    }

    /** A recompile whose output did not change: the child keeps running, the tests of the change run at once. */
    static Optional<TestControl.ReadyGate> nothingReloaded(long millis, Consumer<String> info) {
        info.accept("Recompiled in " + millis + " ms: the compiled output did not change, nothing reloaded.");
        return Optional.of(TestControl.ReadyGate.NOW);
    }

    /** The class roots of the hot swap snapshot: the directories of the application path (Review Focus 1). */
    static List<Path> classRoots(List<Path> appPath) {
        return appPath.stream().filter(Files::isDirectory).toList();
    }

    /** The jars the start-time declarations and the supertypes are read from, each once. */
    static List<Path> dependencyJars(List<Path> modulePath, List<Path> appPath) {
        return java.util.stream.Stream.concat(modulePath.stream(), appPath.stream())
                .filter(Files::isRegularFile).distinct().toList();
    }

    /** The compile source roots outside the build directory: what "the project's own sources" means (rule 4). */
    static List<Path> projectSourceRoots(List<String> compileSourceRoots, Path buildDir) {
        Path build = buildDir.toAbsolutePath().normalize();
        return compileSourceRoots.stream().map(Path::of)
                .filter(root -> !root.toAbsolutePath().normalize().startsWith(build)).toList();
    }

    /**
     * Signals a hot reload: the gate the tests of this change wait for, or empty when the signal could not be written,
     * in which case the caller respawns the child. Once written, the child reloads whatever happens next: a stamp
     * that cannot be read then only costs the wait for the reload, the tests starting at once, never a second reload
     * by a respawn (#138).
     */
    static Optional<TestControl.ReadyGate> signalHotReload(Path reloadFile, String content, StampReader stamps,
            BooleanSupplier childAlive, Consumer<String> warn) {
        try {
            // a redefinition must not overwrite a swap the dev console asked for and the child has not read yet
            Files.writeString(reloadFile, ReloadAck.keepingAPendingSwap(reloadFile, content));
        } catch (IOException e) {
            warn.accept("Cannot signal hot reload (" + e.getMessage() + ") — falling back to a respawn.");
            return Optional.empty();
        }
        try {
            long stamp = stamps.stamp(reloadFile);
            return Optional.of(ReloadAck.gate(reloadFile, stamp, RELOAD_ACK_TIMEOUT, childAlive, warn));
        } catch (IOException e) {
            warn.accept("Tests: cannot read the time of the reload signal (" + e.getMessage()
                    + "); the tests start without waiting for the reload");
            return Optional.of(TestControl.ReadyGate.NOW);
        }
    }

    /**
     * One change of the source loop (spec §2.2). A test-only change runs the tests, and nothing is reloaded. A main
     * change first stops the run in flight and holds the requests, so that no test Maven races the recompile. It then
     * recompiles and reloads, and runs the tests once the reload completed; a failed recompile runs none and lets the
     * held requests run.
     *
     * @param tests {@code null} without continuous testing
     */
    static void onChange(SourceWatcher.Change change, TestControl tests, Reload reload)
            throws IOException, InterruptedException {
        if (!change.main()) {
            if (tests != null && change.test()) {
                tests.changed(Trigger.TEST_CHANGE, TestControl.ReadyGate.NOW);
            }
            return;
        }
        if (tests != null) {
            tests.interrupt();
        }
        Optional<TestControl.ReadyGate> booted = reload.run();
        if (tests == null) {
            return;
        }
        if (booted.isPresent()) {
            tests.changed(Trigger.CHANGE, booted.get());
        } else {
            tests.release();
        }
    }

    /**
     * Runs the recompile, between the two calls that tell which saves it missed. A source saved while it runs, after
     * javac read it, gets a class that looks up to date: without that class, the next recompile compiles it
     * (BUG-20261117-03). A recompile that could not start has no known end, and leaves every class in doubt.
     */
    static int recompile(RecompileRunner recompile, SavedWhileCompiling saved)
            throws IOException, InterruptedException {
        saved.compileStarts();
        int exit = recompile.run();
        saved.compileEnds();
        return exit;
    }

    private Optional<TestControl.ReadyGate> recompileAndReload(RecompileRunner recompile, ChildLaunch launch,
            AtomicReference<ChildJvm> currentChild, Path reloadFile, boolean inJvmReload)
            throws IOException, InterruptedException {
        settlePreviousRequest(reloadFile, currentChild.get());
        long t0 = System.nanoTime();
        FileTime recompileStarted = FileTime.fromMillis(System.currentTimeMillis());
        getLog().info("Changes detected — recompiling: " + recompile.describe());
        int rc;
        try {
            rc = recompile(recompile, savedWhileCompiling);
        } catch (IOException e) {
            getLog().warn("Recompile invocation failed: " + e.getMessage());
            return Optional.empty();
        }
        if (rc != 0) {
            getLog().warn("Compile failed (exit " + rc + "); keeping previous JVM up.");
            return Optional.empty();
        }
        // #799: not when the pom changed the dependencies, the session then restarts on them, nor when they do not
        // resolve, the application then keeps running on the previous ones.
        Consumer<MavenProject> restartOn = next -> {
            restart = next;
            restartSince = recompileStarted;
        };
        if (pomChange != null && !pomChange.reloads(restartOn, getLog()::info, getLog()::warn)) {
            return Optional.empty();
        }
        ChildJvm child = currentChild.get();
        if (inJvmReload && child.isAlive()) {
            // Signal the child: it re-creates its application layer in place.
            Optional<Signal> signal = signalFor(hotSwap, System.nanoTime());
            if (signal.isEmpty()) {
                return nothingReloaded((System.nanoTime() - t0) / 1_000_000, getLog()::info);
            }
            Optional<TestControl.ReadyGate> signalled =
                    signalHotReload(reloadFile, signal.get().content(), ReloadAck::stamp, child::isAlive,
                            getLog()::warn);
            if (signalled.isPresent()) {
                pendingStamp = pendingStamp(reloadFile);
                getLog().info(hostLine((System.nanoTime() - t0) / 1_000_000, signal.get()));
                return signalled;
            }
        }
        if (hotSwap != null) {
            // A fresh child loads the output on disk: the next request swaps, the safe side, and its sessions are
            // checked against that output.
            hotSwap.respawned();
        }
        child.stop(Duration.ofMillis(gracePeriodMillis));
        ChildJvm next = newChild(launch);
        long pid = next.start();
        currentChild.set(next);
        watchChild(next, Thread.currentThread());
        getLog().info("Reloaded in " + (System.nanoTime() - t0) / 1_000_000 + " ms (pid=" + pid + ").");
        return Optional.of(TestControl.ReadyGate.NOW);
    }

    /**
     * Before the next recompile of a hot swap session: waits for the child to acknowledge the previous request, so
     * that the next one is classified against the output it runs (design §2).
     */
    private void settlePreviousRequest(Path reloadFile, ChildJvm child) throws InterruptedException {
        if (hotSwap == null || pendingStamp.isEmpty()) {
            return;
        }
        long stamp = pendingStamp.getAsLong();
        pendingStamp = OptionalLong.empty();
        if (ReloadAck.await(reloadFile, stamp, RELOAD_ACK_TIMEOUT, child::isAlive)) {
            hotSwap.acknowledged();
        } else {
            hotSwap.lost();
        }
    }

    /** The stamp of the request just written; empty, and the session told, when it cannot be read. */
    private OptionalLong pendingStamp(Path reloadFile) {
        if (hotSwap == null) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(ReloadAck.stamp(reloadFile));
        } catch (IOException _) {
            hotSwap.lost();
            return OptionalLong.empty();
        }
    }

    /** Comma-separated directories, relative to {@code projectDir}; blanks skipped. Shared with {@code vidocq:test}. */
    static List<Path> parseDirs(Path projectDir, String csv) {
        List<Path> result = new ArrayList<>();
        for (String s : csv.split(",", -1)) {
            String trimmed = s.trim();
            if (!trimmed.isEmpty()) {
                result.add(projectDir.resolve(trimmed));
            }
        }
        return result;
    }

    /**
     * The module path and the application path the child JVM is launched against. Layout
     * matches what {@link io.vidocq.runtime.maven.VidocqPackageMojo} ships in
     * {@code lib/}: the freshly compiled project classes plus every resolved
     * runtime/compile artifact. In layer mode the application classes travel through
     * {@code -Dvidocq.app.path} instead: a module must not be on both paths.
     */
    private ApplicationLaunch.Layered buildLaunch(LayerSplit.Mode mode) throws MojoExecutionException {
        Path build = buildDirPath();
        Path classes = classesDir.toPath();
        Consumer<Path> modularized = jar -> getLog().info("dev: using modularized copy of " + jar.getFileName());
        if (!layerMode) {
            return new ApplicationLaunch.Layered(ApplicationLaunch.modulePath(project, build, classes, false,
                    modularized), List.of(), Map.of(), LayerSplit.Mode.CLASSES);
        }
        return launchPaths(project, build, classes, mode, modularized,
                id -> { /* vidocq:dev keeps a declared dev-only jar, nothing is dropped */ },
                new ApplicationLaunch.LayerOptions(LayerSplit.patterns(appLayerKeep), LayerSplit.requested(appLayer),
                        message -> getLog().warn(message)));
    }

    /**
     * The module path and the application path of the child, by {@code vidocq.app.layer}. A declared dev-only jar
     * is kept (a declared console stays), so nothing is ever reported dropped.
     */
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
            return ApplicationLaunch.layered(project, build, classes, modularized, false, dropped, options);
        }
        return new ApplicationLaunch.Layered(
                ApplicationLaunch.modulePath(project, build, classes, true, modularized, false, dropped),
                ApplicationLaunch.appPath(classes, true), Map.of(), LayerSplit.Mode.CLASSES);
    }

    /**
     * {@code ${project.build.directory}}, falling back to the parent of the (always
     * injected) classes directory ({@code target/classes} → {@code target}) when Maven
     * did not inject it.
     */
    private Path buildDirPath() {
        return (buildDir != null ? buildDir : classesDir.getParentFile()).toPath();
    }

    /**
     * The dev tools for the child's module path: nothing without Chappe (a CLI application gets no dev tool, and
     * a companion's live panel has no console to show it), otherwise the console, then each extension's companion.
     * {@code onPath} holds the keys an earlier step already added; the console step adds its own, so a companion
     * whose transitive dependencies include the SPI never adds it again (spec §5.3 "never twice").
     */
    static List<Path> devTools(Collection<Artifact> artifacts, Function<Set<String>, List<Path>> console,
            DevCompanions.Resolver resolver, Consumer<String> warn, Consumer<String> info, Set<String> onPath) {
        if (!DevConsoleJars.needsConsole(artifacts)) {
            info.accept("Dev tools: no dev console, it needs vidocq-runtime-chappe-webserver-extension");
            return List.of();
        }
        List<Path> jars = new ArrayList<>(console.apply(onPath));
        jars.addAll(DevCompanions.collect(artifacts, resolver, warn, info, onPath));
        return jars;
    }

    /**
     * Puts the dev tools on the child's paths: the module path, except a companion whose manifest says
     * {@value LayerSplit#APPLICATION_LAYER_ATTRIBUTE}{@code : true}. Such a companion reads the application's
     * framework, which rides in the application layer (Vaadin), so it rides there too, as the layer split does with
     * its extension (hot swap design §5). The legacy launch has no application layer: everything goes on the module
     * path.
     */
    static void addDevTools(List<Path> devTools, boolean layerMode, List<Path> modulePath, List<Path> appPath) {
        for (Path jar : devTools) {
            (layerMode && DevCompanions.ridesInTheApplicationLayer(jar) ? appPath : modulePath).add(jar);
        }
    }

    /**
     * The dev console, its SPI and its key reader (Vidocq/vidocq#143, #1000), resolved through Aether under this
     * plugin's own version, unless the application already has them or lacks Chappe; the key reader only for a
     * console that requires it ({@link DevConsoleJars#resolveMissing}). Never a
     * {@code vidocq-runtime-maven-plugin} dependency: {@code vidocq-runtime-devconsole-extension} sits inside the
     * {@code vidocq-runtime-extensions} reactor tree, whose parent pom activates this very plugin (checkpom) as a
     * build tool on every extension — a compile/runtime edge back onto it from here would make the reactor cyclic.
     *
     * <p>A jar that cannot be resolved (offline, or the local repository was never populated with this plugin's
     * own release) costs the console only: a warning is logged and {@code vidocq:dev} continues without it, the
     * same graceful degradation {@link DevCompanions#collect} gives an unresolvable companion. It never fails the
     * goal.</p>
     *
     * @param addedKeys collects the {@code groupId:artifactId} of every jar actually added, so the caller can seed
     *                  {@link DevCompanions#collect} with them (spec §5.3 "never twice")
     */
    private List<Path> resolveDevConsole(Set<String> addedKeys) {
        // The console follows the application's Vidocq runtime, not this plugin (#148).
        String version = DevConsoleJars.runtimeVersion(project.getArtifacts(), pluginVersion);
        String mismatch = DevConsoleJars.versionWarning(version, pluginVersion);
        if (mismatch != null && !DevConsoleJars.missingKeys(project.getArtifacts(), addedKeys).isEmpty()) {
            getLog().warn(mismatch);
        }
        // Only what the project does not declare and no earlier step added: a declared console needs no repository.
        // A partial console (e.g. missing its SPI) would fail the child's boot: none at all then.
        return DevConsoleJars.resolveMissing(project.getArtifacts(), addedKeys,
                key -> resolveConsoleArtifact(key, version), getLog()::info);
    }

    /**
     * {@code key} ({@code groupId:artifactId}) at {@code version}, the application's Vidocq runtime version
     * ({@link DevConsoleJars#runtimeVersion}), resolved through Aether as a jar from the project's and the plugin
     * repositories, or
     * {@code null} — with a warning, never a build failure — when it cannot be resolved (e.g. offline on a first
     * run before {@code vidocq-runtime-devconsole-extension} was ever installed locally).
     */
    private Artifact resolveConsoleArtifact(String key, String version) {
        int colon = key.indexOf(':');
        String groupId = key.substring(0, colon);
        String artifactId = key.substring(colon + 1);
        ArtifactRequest request = new ArtifactRequest();
        request.setArtifact(new DefaultArtifact(groupId, artifactId, "jar", version));
        request.setRepositories(DevConsoleJars.repositories(remoteRepos, pluginRepos));
        try {
            ArtifactResult result = repoSystem.resolveArtifact(repoSession, request);
            Artifact resolved = new org.apache.maven.artifact.DefaultArtifact(groupId, artifactId, version,
                    RUNTIME_SCOPE, "jar", "", new DefaultArtifactHandler("jar"));
            resolved.setFile(result.getArtifact().getFile());
            return resolved;
        } catch (ArtifactResolutionException _) {
            getLog().warn("Dev tools: cannot resolve " + key + ":" + version + " (the dev console, at the version of"
                    + " the application's Vidocq runtime" + (version.equals(pluginVersion) ? "" : "; this plugin is "
                    + pluginVersion) + "); vidocq:dev continues without it. Run the build once online, or mvn -U.");
            return null;
        }
    }

    /** The module of the hot swap agent, {@code vidocq-runtime-dev-agent}. */
    static final String AGENT_MODULE = "io.vidocq.runtime.dev.agent";

    private static final String AGENT_ARTIFACT = "vidocq-runtime-dev-agent";

    /**
     * The hot swap agent of the child, or why it runs without one.
     *
     * @param jar the agent's jar, {@code null} without it
     * @param off why there is no agent, such as {@code vidocq.dev.hotSwap=false}; {@code null} with it
     */
    record AgentChoice(Path jar, String off) {

        /** The startup line without an agent: {@code Hot swap off: vidocq.dev.hotSwap=false, every change ...}. */
        Optional<String> offLine(boolean inJvmReload) {
            if (jar != null) {
                return Optional.empty();
            }
            String change = inJvmReload ? "swaps the application layer" : "restarts the application";
            return Optional.of("Hot swap off: " + off + ", every change " + change);
        }
    }

    /**
     * The agent only with the layer mode, the in-JVM reload and {@code vidocq.dev.hotSwap} on, and when
     * {@code resolve} finds it at {@code version}: a runtime older than the agent has none (design §1).
     */
    static AgentChoice agentChoice(boolean layerMode, boolean hotReload, boolean hotSwap, String version,
            Function<String, Optional<Path>> resolve) {
        if (!layerMode) {
            return new AgentChoice(null, "vidocq.dev.layer=false");
        }
        if (!hotReload) {
            return new AgentChoice(null, "vidocq.dev.hotReload=false");
        }
        if (!hotSwap) {
            return new AgentChoice(null, "vidocq.dev.hotSwap=false");
        }
        return resolve.apply(version).map(jar -> new AgentChoice(jar, null))
                .orElseGet(() -> new AgentChoice(null, AGENT_ARTIFACT + " " + version + " not found"));
    }

    /**
     * Puts the agent on the child's module path, resolves its module and names its jar in {@code -javaagent}: the JVM
     * then loads {@code premain} from the named module, the one the core reads (design §1).
     */
    static void addAgent(AgentChoice agent, List<Path> modulePath, List<String> jvmArgs) {
        if (agent.jar() == null) {
            return;
        }
        modulePath.add(agent.jar());
        jvmArgs.addAll(List.of("--add-modules", AGENT_MODULE, "-javaagent:" + agent.jar()));
    }

    /**
     * The base version of the application's {@code vidocq-runtime-core}, which the agent follows; {@code fallback}
     * without it.
     */
    static String coreVersion(Collection<Artifact> projectArtifacts, String fallback) {
        return projectArtifacts.stream()
                .filter(artifact -> "io.vidocq.runtime".equals(artifact.getGroupId())
                        && "vidocq-runtime-core".equals(artifact.getArtifactId()))
                .map(Artifact::getBaseVersion).findFirst().orElse(fallback);
    }

    /** The agent's jar at {@code version}, from the project's and the plugin repositories; empty when not found. */
    private Optional<Path> resolveAgent(String version) {
        ArtifactRequest request = new ArtifactRequest();
        request.setArtifact(new DefaultArtifact("io.vidocq.runtime", AGENT_ARTIFACT, "jar", version));
        request.setRepositories(DevConsoleJars.repositories(remoteRepos, pluginRepos));
        try {
            return Optional.of(repoSystem.resolveArtifact(repoSession, request).getArtifact().getFile().toPath());
        } catch (ArtifactResolutionException _) {
            return Optional.empty();
        }
    }

    /**
     * {@code coordinates} and the runtime dependencies it needs, through Maven's own resolution and repositories: not
     * its optional ones ({@link DevCompanions#WITHOUT_OPTIONAL}).
     */
    private List<DevCompanions.Resolved> resolveRuntime(String coordinates) throws DependencyResolutionException {
        Dependency root = new Dependency(new DefaultArtifact(coordinates), RUNTIME_SCOPE);
        CollectRequest collect = new CollectRequest(root, remoteRepos);
        DependencyRequest request = new DependencyRequest(collect, DependencyFilterUtils.andFilter(
                DependencyFilterUtils.classpathFilter(RUNTIME_SCOPE), DevCompanions.WITHOUT_OPTIONAL));
        List<DevCompanions.Resolved> jars = new ArrayList<>();
        DependencyResult result = repoSystem.resolveDependencies(repoSession, request);
        for (ArtifactResult artifactResult : result.getArtifactResults()) {
            org.eclipse.aether.artifact.Artifact artifact = artifactResult.getArtifact();
            jars.add(new DevCompanions.Resolved(artifact.getGroupId() + ":" + artifact.getArtifactId(),
                    artifact.getFile().toPath()));
        }
        return jars;
    }

    /**
     * Adds the {@code -Dvidocq.*} properties of the Maven command line that configure the application — the
     * same set {@code vidocq:run} forwards ({@link VidocqRunMojo#forwarded}). The child is another JVM, so
     * {@code mvn vidocq:dev -Dvidocq.devconsole.port=9000} would otherwise never reach it. What the child
     * already gets wins, a {@code vidocq.dev.systemProperties} entry included, as it does for {@code vidocq:run};
     * it runs before the colour policy is chosen, so an explicit {@code -Dvidocq.console.color} is seen there.
     */
    static void forwardCommandLine(Map<String, String> props, Properties userProperties) {
        VidocqRunMojo.forwarded(userProperties).forEach(props::putIfAbsent);
    }

    private Map<String, String> buildSystemProperties() {
        Map<String, String> props = new LinkedHashMap<>();
        props.put("vidocq.profile", profile);
        if (extraSystemProperties != null && !extraSystemProperties.isBlank()) {
            for (String pair : extraSystemProperties.split(",", -1)) {
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                props.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
            }
        }
        forwardCommandLine(props, session == null ? new Properties() : session.getUserProperties());
        // The child inherits Maven's streams, so it inherits Maven's colour policy: without this, an IDE
        // Maven console (no TTY, no idea_rt.jar agent) turns the runtime's colours off while Maven's own
        // lines stay coloured.
        ConsoleColors.forChild(props.containsKey(ConsoleColors.COLOR_KEY)).ifPresent(choice -> {
            props.put(ConsoleColors.COLOR_KEY, choice.mode());
            getLog().debug("dev: " + choice.logLine());
        });
        return props;
    }

    /**
     * JVM args for the child: the verbatim {@code extraJvmArgs} plus, when {@link #debug} is on, a
     * JDWP agent ({@code server=y}, suspend per {@link #debugSuspend}, listening on
     * {@link #debugHost}:{@link #debugPort}).
     */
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
     * Checks the debug port before anything is built or started, when {@link #debug} is on: a busy default port
     * moves the agent to a free one with a warning, a busy port the user set fails the goal
     * ({@link JdwpAgent#withFreePort}, BUG-20261114-03). Every child of the session then uses that agent.
     */
    // package-private for the unit test.
    void checkDebugPort() throws MojoExecutionException {
        if (debug) {
            checkedAgent = debugAgent().withFreePort(debugPort != null, DEBUG_PORT_KEY, getLog()::warn);
        }
    }

    /**
     * Announces the debug agent, when {@link #debug} is on, with the risk and the key that turns it off, and warns
     * when its host lets other machines reach it. JDWP asks nobody who they are, and every account of the machine
     * reaches the loopback interface, so even the default host lets another local user run code as the developer
     * (BUG-20261219-50).
     */
    // package-private for the tests of the warning.
    void logDebugAgent() {
        if (!debug) {
            return;
        }
        JdwpAgent agent = debugAgent();
        getLog().info("Debug agent (JDWP) on " + agent.where()
                + (debugSuspend ? " — child suspends until a debugger attaches" : " — attach any time")
                + ". JDWP has no authentication: any local user can attach and run code as you. Turn it off with -D"
                + DEBUG_KEY + "=false.");
        agent.exposure("vidocq.dev.debugHost").ifPresent(getLog()::warn);
    }

    private static List<String> splitArgs(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(Arrays.asList(raw.trim().split("\\s+")));
    }

    /**
     * Folds the dev services' properties into the child's system properties, and marks each key the child gets
     * from a provider with {@code vidocq.dev.provided.<key>=<provider id>}, for example
     * {@code vidocq.dev.provided.vidocq.pool.audit.url=postgres}.
     *
     * <p>A value the child already gets, such as a {@code vidocq.dev.systemProperties} entry, always wins, and its
     * key is not marked: the child does not see the provider's value there. The marker is how the
     * application tells a dev-service datasource from a hand-set one, and only says who provided the key, never what:
     * it is read like any other configuration, and {@code vidocq.dev.*} is exempt from the configuration key audit.</p>
     */
    // package-private for the unit test.
    static void foldDevServiceProperties(Map<String, String> sysProps, Map<String, String> injected,
            Map<String, String> providers) {
        DevServicesSession.fold(injected, providers, sysProps);
    }

    /**
     * {@code vidocq.dev.devServices}, first match wins (spec §5, {@link DevServicesFlag}): the explicit value — a
     * {@code -D} or the goal's configuration — then the application's own files, then on.
     */
    // package-private for the unit test.
    boolean devServicesEnabled(Function<String, Optional<String>> files) throws MojoExecutionException {
        try {
            return DevServicesFlag.enabled(Optional.ofNullable(devServices).map(String::valueOf), files, true);
        } catch (IllegalArgumentException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
    }

    /**
     * The outputs the test runs build: the test one. The main output is the recompile's, and a run that compiled the
     * main sources too, then was stopped by a change, left the recompile nothing to compile and a class missing
     * (BUG-20261117-01). The output comes with the test sources of the project: one saved while a run compiled it
     * is compiled by the next run (BUG-20261117-03).
     */
    // package-private for the unit test.
    TestOutputs testOutputs() {
        return TestOutputs.ofVidocqDev(new TestOutputs.Output(Path.of(project.getBuild().getTestOutputDirectory()),
                projectSourceRoots(project.getTestCompileSourceRoots(), buildDirPath())));
    }

    /**
     * {@code vidocq.dev.continuousTesting}, first match wins (spec §2.1), as {@link #devServicesEnabled}: the explicit
     * value, then the application's own files, then {@code paused} when the project has {@code src/test/java}
     * (#798), {@code false} otherwise.
     */
    // package-private for the unit test.
    ContinuousTesting.Mode continuousTestingMode(Path projectDir, Function<String, Optional<String>> files)
            throws MojoExecutionException {
        try {
            return ContinuousTesting.Mode.resolve(CONTINUOUS_TESTING_KEY, Optional.ofNullable(continuousTesting),
                    files, Files.isDirectory(projectDir.resolve("src/test/java"))
                            ? ContinuousTesting.Mode.PAUSED : ContinuousTesting.Mode.OFF);
        } catch (IllegalArgumentException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
    }

    /**
     * Stops continuous testing: the request polling, then the run in flight, cancelled, then the tests' own dev
     * services (BUG-20261114-08). All are idempotent; the lock makes the shutdown hook and {@code finally} wait for each
     * other, as {@link #closeDevServices} does, so that neither returns while the tests' containers still stop.
     */
    synchronized void closeTesting(ContinuousTesting testing, TestRequestFile requests) {
        if (requests != null) {
            requests.close();
        }
        if (testing != null) {
            testing.close();
        }
    }

    /**
     * Closes {@code session} (if not {@code null}), {@code synchronized} on this mojo instance: the shutdown
     * hook and {@code execute()}'s own {@code finally} block both call this, and {@link
     * DevServicesSession#close()} only guards itself against running twice — its second caller returns
     * immediately, without waiting for the first call to actually finish stopping the containers. The lock
     * here forces the second caller to wait until the first one's {@code close()} has fully returned, so
     * neither the hook nor {@code finally} can move on (and let the JVM believe shutdown is complete) while a
     * container is still being torn down.
     */
    // package-private for the unit test of the close-exactly-once wiring.
    synchronized void closeDevServices(DevServicesSession session) {
        if (session != null) {
            session.close();
        }
    }

    // Package-private accessors used in unit tests — keep at the bottom so the
    // execute() flow is the first thing a reader sees.
    void setAppLayer(String appLayer) { this.appLayer = appLayer; }
    void setLayerMode(boolean layerMode) { this.layerMode = layerMode; }
    void setProject(MavenProject project) { this.project = project; }
    void setSession(MavenSession session) { this.session = session; }
    void setMainModule(String mainModule) { this.mainModule = mainModule; }
    void setMainClass(String mainClass) { this.mainClass = mainClass; }
    void setBaseDir(File baseDir) { this.baseDir = baseDir; }
    void setBuildDir(File buildDir) { this.buildDir = buildDir; }
    void setClassesDir(File classesDir) { this.classesDir = classesDir; }
    void setDevServices(Boolean devServices) { this.devServices = devServices; }
    void setContinuousTesting(String continuousTesting) { this.continuousTesting = continuousTesting; }
    void setExtraSystemProperties(String s) { this.extraSystemProperties = s; }
    void setProfile(String profile) { this.profile = profile; }
    Map<String, String> debugSystemProperties() { return buildSystemProperties(); }
    void setExtraJvmArgs(String s) { this.extraJvmArgs = s; }
    void setDebugOptions(boolean debug, Integer port, boolean suspend) {
        this.debug = debug;
        this.debugPort = port;
        this.debugSuspend = suspend;
    }
    void setDebugHost(String debugHost) { this.debugHost = debugHost; }
    void setDefaultDebugPort(int defaultDebugPort) { this.defaultDebugPort = defaultDebugPort; }
    void setWatchDirs(String watchDirs) { this.watchDirs = watchDirs; }
    void setTestWatchDirs(String testWatchDirs) { this.testWatchDirs = testWatchDirs; }
    void setHotReload(boolean hotReload) { this.hotReload = hotReload; }
    void setHotSwap(boolean hotSwap) { this.hotSwapEnabled = hotSwap; }
    List<String> debugJvmArgs() { return buildJvmArgs(); }
}
