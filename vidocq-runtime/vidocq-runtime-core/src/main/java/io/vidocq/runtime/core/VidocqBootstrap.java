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
package io.vidocq.runtime.core;

import io.vidocq.vauban.core.container.VaubanContainer;
import io.vidocq.vauban.core.container.VaubanContainerBuilder;
import io.vidocq.runtime.core.banner.BuildInfo;
import io.vidocq.runtime.core.banner.LaunchModeResolver;
import io.vidocq.runtime.core.banner.StartupBanner;
import io.vidocq.runtime.core.banner.StartupIdentity;
import io.vidocq.runtime.core.config.ApplicationConfigFiles;
import io.vidocq.runtime.core.config.ConfigKeyAudit;
import io.vidocq.runtime.core.config.EnvironmentVariableAudit;
import io.vidocq.runtime.core.config.VidocqConfigImpl;
import io.vidocq.runtime.core.console.ConsoleLogging;
import io.vidocq.runtime.core.console.ConsoleSupport;
import io.vidocq.runtime.core.report.CoreSections;
import io.vidocq.runtime.core.report.DisplayPaths;
import io.vidocq.runtime.core.report.Section;
import io.vidocq.runtime.core.report.StartupAnomalies;
import io.vidocq.runtime.core.report.StartupContributors;
import io.vidocq.runtime.core.report.StartupRecorder;
import io.vidocq.runtime.core.report.StartupReport;
import io.vidocq.runtime.core.report.VerbosityResolver;
import io.vidocq.runtime.spi.ContainerCustomizer;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.config.StartProperties;
import io.vidocq.runtime.spi.VidocqConfiguration;
import io.vidocq.runtime.spi.Suspendable;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.runtime.spi.report.LaunchMode;
import io.vidocq.runtime.spi.report.StartupReportContributor;
import io.vidocq.runtime.spi.report.StartupReportView;
import io.vidocq.runtime.spi.report.Verbosity;
import jakarta.enterprise.inject.spi.BeanManager;

import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Vidocq lifecycle orchestrator.
 * <p>
 * Startup sequence:
 * <ol>
 *   <li>Loading configuration</li>
 *   <li>Discovery of extensions (ServiceLoader, sorted by priority)</li>
 *   <li>{@code extension.configure(config)}</li>
 *   <li>Creation of the {@link VaubanContainerBuilder}, {@code extension.beforeStart(customizer)}</li>
 *   <li>Build the {@link VaubanContainer} (CDI boot)</li>
 *   <li>{@code extension.onStart(context)}</li>
 *   <li>The audit of the configuration keys, then the startup report and its contributors</li>
 *   <li>Registering the shutdown hook</li>
 *   <li>Block on {@link #awaitShutdown()}</li>
 * </ol>
 *
 * <p>The startup report is one INFO record of {@code io.vidocq.startup}, just before
 * {@code Vidocq - Started in}, which stays the last line of a boot; its level is
 * {@code vidocq.startup.report}. Its {@link io.vidocq.runtime.spi.report.StartupReportContributor contributors},
 * the extensions that are ones then the services of the context class loader, are called at every level, after
 * every {@code onStart}, each isolated: one that fails loses its section, never the boot. A boot that fails, in
 * {@link #configure()} or in {@link #start()}, logs one WARNING record naming the phase that failed, the time
 * spent and the anomalies already logged (in a dev launch, with the partial report), then lets the same
 * exception through, untouched. A boot that fails in {@link #start()} then stops what it started: every extension
 * whose {@code beforeStart} was called gets its {@code onStop}, in reverse order, the container is closed if it was
 * built, and the bootstrap counts as stopped; a failure of that cleanup is logged, never thrown in place of the first.
 *
 * <p>The extensions read the report through {@link ExtensionContext#startupReport()}, a read-only view published
 * once it is written and withdrawn when the boot {@linkplain #shutdown() stops}: the dev console shows it while
 * the application runs, from its own threads. While the dev console is on, the contributors are given the
 * {@code detailed} level whatever the level of the report, so that the console has every row; the report is still
 * logged at its own level.
 *
 * <p><b>Vidocq lifecycle orchestrator.</b></p>
 */
public final class VidocqBootstrap {

    /** The start property that lets a test put an instance behind the client proxies of a bean: {@code true}. */
    public static final String INSTANCE_OVERRIDES = "vauban.instance-overrides";

    private static final System.Logger LOG = System.getLogger(VidocqBootstrap.class.getName());

    /**
     * The configuration keys the core reads itself. The audit merges them with every extension's
     * {@link VidocqExtension#configKeys()}, so a typo under these namespaces is reported too.
     */
    static final Set<String> CORE_CONFIG_KEYS = Set.of(
            ConsoleLogging.LOG_CONSOLE_KEY,
            ConsoleSupport.COLOR_KEY,
            StartupBanner.MODE_KEY,
            StartupBanner.LOCATION_KEY,
            LaunchModeResolver.MODE_KEY,
            VerbosityResolver.KEY,
            RefusedRecord.REQUIRE_KEY);

    /**
     * Whether a bootstrap of this JVM was configured already. The dev reload loop boots again in the same
     * JVM, and only its first boot gets the detailed startup report by default: this is the one piece of
     * report state that is the JVM's rather than a boot's.
     */
    private static final AtomicBoolean BOOTED = new AtomicBoolean();

    private final CountDownLatch shutdownLatch = new CountDownLatch(1);
    private Thread shutdownHook;
    /** The thread running {@link #shutdown()}; the others wait for it, and it returns at once when re-entered. */
    private final AtomicReference<Thread> stopper = new AtomicReference<>();
    /** The thread inside {@link #start()}, {@code null} outside of it. */
    private final AtomicReference<Thread> booter = new AtomicReference<>();
    /** Completed when {@link #start()} returns or fails; {@code join} waits whatever the interrupt status. */
    private final CompletableFuture<Void> bootFinished = new CompletableFuture<>();
    /** Completed with {@link #shutdownLatch}, for the threads that wait for another one's stop. */
    private final CompletableFuture<Void> stopFinished = new CompletableFuture<>();
    /** A stop asked for by the booting thread itself, performed when its boot completes. */
    private volatile boolean stopRequested;

    private VidocqConfig config;
    /** The class loader the configuration of this boot is registered under; {@code null} before and after it. */
    private ClassLoader configLoader;
    private VidocqConfiguration configuration;
    private List<VidocqExtension> extensions = List.of();
    /** How many extensions, from the first, had their {@code beforeStart} called: those a failed boot stops. */
    private int beforeStartCalled;
    private List<String> additionalBeanClassNames;
    private VaubanContainer container;
    /** The banner mode forced by the embedding code, or {@code null} when the configuration decides. */
    private BannerMode bannerOverride;
    /** {@link #configure(List)}: an Arquillian or TCK deployment, which gets the one-line banner. */
    private boolean embeddedDeployment;
    /** The launch of this boot, resolved by {@link #configure()}; {@code null} before. */
    private StartupBanner.Launch launch;
    /** How much the startup report of this boot shows, resolved by {@link #configure()}; nothing before. */
    private Verbosity verbosity = Verbosity.OFF;
    /** {@link #enrichedReader()}, built on first use. */
    private Function<Path, List<String>> enrichedReader;
    /** What this boot records for its report, from {@link #configure()} on. */
    private StartupRecorder recorder;
    /** The report of this boot, once {@link #start()} ended or a phase failed; read by the extensions' threads. */
    private final AtomicReference<StartupReport> startupReport = new AtomicReference<>();
    /**
     * The contributors whose sections the report of this boot has, the very instances, in report order; empty
     * before the report and once the boot stops.
     */
    private final AtomicReference<List<StartupReportContributor>> reportContributors = new AtomicReference<>(List.of());
    /**
     * The read-only view of the report of this boot that {@link ExtensionContext#startupReport()} answers:
     * {@code null} until the report is written, and again from {@link #shutdown()} on.
     */
    private final AtomicReference<StartupReportView> reportView = new AtomicReference<>();
    /** The extensions to boot instead of those the {@link java.util.ServiceLoader} finds, for tests. */
    private List<VidocqExtension> givenExtensions;
    /** Runs when this boot stops, before any extension stops: see {@link #beforeStop(Runnable)}. */
    private Runnable beforeStop = () -> {};
    /** Run when this boot stops, before the extensions stop: see {@link #releaseOnStop(Runnable)}. */
    private final List<Runnable> releaseOnStop = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The handover store of the reload loop of {@code vidocq:dev}; {@code null} in any other boot. */
    private DevHandoverStore devHandover;
    /**
     * Top-chrono taken during the construction of the bootstrap (= just after the entry
     * from {@code Vidocq.main()} via {@link #create()}). Comparable to {@code
     * StopWatch} started by {@code SpringApplication.run()} of Spring Boot.
     */
    private final long startTime = System.nanoTime();

    /**
     * The module of the application class that called {@link #create()}, or {@code null}: for the start checks of a
     * test that starts Vidocq itself, which gives the runtime no other way to know its application (BUG-20261221-55).
     */
    private final Module creatorModule;

    private VidocqBootstrap(Module creatorModule) {
        this.creatorModule = creatorModule;
    }

    /**
     * Creates a new bootstrap instance.
     */
    public static VidocqBootstrap create() {
        // Embedders that skip Vidocq.main get the console logging too, before the first log line.
        ConsoleLogging.installIfDefault();
        Class<?> caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).getCallerClass();
        return new VidocqBootstrap(applicationCaller(caller.getModule()));
    }

    /**
     * The application module the start checks look at: {@link Vidocq#applicationModule()}, else the module of the
     * application class that called {@link #create()}; {@code null} when there is neither.
     */
    Module checkedApplicationModule() {
        Module known = Vidocq.applicationModule();
        return known != null ? known : creatorModule;
    }

    /** {@code caller} when it can be the application's module: named, and neither the runtime's nor the JDK's. */
    static Module applicationCaller(Module caller) {
        if (caller == null || !caller.isNamed()) {
            return null;
        }
        String name = caller.getName();
        boolean platform = caller.getLayer() == ModuleLayer.boot() && ModuleLayer.boot().configuration()
                .findModule(name).flatMap(m -> m.reference().location()).map(uri -> "jrt".equals(uri.getScheme()))
                .orElse(false);
        return platform || name.startsWith("io.vidocq.runtime.") ? null : caller;
    }

    /**
     * Forces the startup banner mode, whatever {@code vidocq.banner.mode} says: for code that embeds
     * Vidocq and owns its standard output, such as a tool whose output is data
     * ({@code VidocqBootstrap.create().banner(BannerMode.OFF).configure()}).
     *
     * @param mode the mode, or {@code null} to let the configuration decide
     * @return this bootstrap
     */
    public VidocqBootstrap banner(BannerMode mode) {
        this.bannerOverride = mode;
        return this;
    }

    /**
     * Gives this boot configuration properties of its own, above the system properties and below nothing else
     * ({@link StartProperties}): they hold until it stops, or until its boot fails. Call it before
     * {@link #configure()}.
     *
     * <p>Internal: for {@code @VidocqTest(properties)}, which boots the application in the test JVM; no
     * compatibility promise.</p>
     *
     * @param properties the properties, copied
     * @return this bootstrap
     */
    public VidocqBootstrap properties(Map<String, String> properties) {
        StartProperties.set(properties);
        return this;
    }

    /**
     * Phase 1: loads the configuration, resolves the launch mode and the level of the startup report, prints
     * the startup banner (once per JVM) and discovers the extensions. A failure is reported (see the class
     * description) and thrown as it is.
     */
    public VidocqBootstrap configure() {
        StartupRecorder configuring = new StartupRecorder();
        this.recorder = configuring;
        configuring.begin("configure");
        try {
            configure(configuring);
        } catch (RuntimeException | Error e) {
            // No stop follows a failed configuration: the properties of this boot end here.
            endConfiguration();
            bootFailed(e);
            throw e;
        }
        configuring.end();
        return this;
    }

    /**
     * Ends the configuration of this boot: forgets its own properties and takes its MicroProfile Config out of the
     * registry, which would otherwise keep the stopped application reachable and hand its values to the next boot of
     * this JVM. Does nothing the second time.
     */
    private void endConfiguration() {
        StartProperties.clear();
        ClassLoader loader = configLoader;
        configLoader = null;
        try {
            VidocqConfigImpl.release(loader);
        } catch (RuntimeException | LinkageError unreleased) {
            LOG.log(System.Logger.Level.WARNING, "The configuration of the stopped application was not released",
                    unreleased);
        }
    }

    private void configure(StartupRecorder recorder) {
        // Universal-loader mode: embedders that skip Vidocq.main (the CLI boots
        // in-process) still get the application layer when -Dvidocq.app.path is set —
        // configuration sources below read through the loader installed here. No-op when
        // the property is absent or the layer is already in place.
        VidocqAppLayer.installIfConfigured();
        // A library reflecting into a package the application does not open fails at run time, where the build
        // checks cannot look: the logged failure then names the opens line (BUG-20261031-15).
        ModuleAccessDiagnostics.install();

        ApplicationConfigFiles.requireNamedFile();
        // The configuration of the application is MicroProfile Config's, registered under this class loader until
        // the boot stops: the application, the container and the extensions read the same one.
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        this.configLoader = context != null ? context : VidocqBootstrap.class.getClassLoader();
        this.config = new VidocqConfigImpl();
        // vidocq.properties is visible from here: vidocq.log.console and vidocq.console.color.
        ConsoleLogging.applyConfiguration(config);
        // An invalid value of either key is reported once per boot, then read as auto.
        checkedSetting(config, LaunchModeResolver.MODE_KEY, LaunchModeResolver::isSetting, LaunchModeResolver.ACCEPTED,
                recorder::anomaly);
        String report = checkedSetting(config, VerbosityResolver.KEY, VerbosityResolver::isSetting,
                VerbosityResolver.ACCEPTED, recorder::anomaly);
        // Every boot resolves its own launch, the reloads of the dev loop included: the extensions read
        // it through ExtensionContext.launchMode(), and the configuration may have changed since.
        StartupBanner.Launch resolved = resolveLaunch(config);
        this.launch = resolved;
        this.verbosity = VerbosityResolver.resolve(report, launchMode(), embeddedDeployment,
                BOOTED.compareAndSet(false, true));
        // The banner needs the configuration (vidocq.banner.*) and comes before the first boot log line.
        StartupBanner.showOnce(config, () -> resolved);
        LOG.log(System.Logger.Level.INFO, "Vidocq - Configuration phase");
        this.configuration = new VidocqConfigurationImpl(config);
        this.extensions = givenExtensions != null ? givenExtensions : ExtensionLoader.load();

        for (VidocqExtension ext : extensions) {
            recorder.step("configure " + nameOf(ext));
            configure(ext);
        }
    }

    /** Both forms of {@code configure}: the deprecated one first, for an extension written before 0.6.0. */
    @SuppressWarnings("deprecation")
    private void configure(VidocqExtension extension) {
        extension.configure(configuration);
        extension.configure(config);
    }

    /**
     * Phase 1 (variant): configure with additional bean classes.
     * Used by the Arquillian container to inject deployment classes.
     */
    public VidocqBootstrap configure(java.util.List<String> additionalBeanClassNames) {
        this.embeddedDeployment = true;
        configure();
        this.additionalBeanClassNames = additionalBeanClassNames;
        return this;
    }

    /**
     * Phase 2: booting the CDI container and starting the extensions, then the startup report. A failure is
     * reported, what the boot started is stopped (see the class description), and the failure is thrown as it is.
     */
    public VidocqBootstrap start() {
        booter.set(Thread.currentThread());
        try {
            doStart();
        } finally {
            booter.set(null);
            bootFinished.complete(null);
        }
        if (stopRequested) {
            // asked for from an onStart or a Startup observer: honoured now that the boot is complete
            shutdown();
        }
        return this;
    }

    private VidocqBootstrap doStart() {
        LOG.log(System.Logger.Level.INFO, "Vidocq - Starting");
        if (recorder == null) {
            recorder = new StartupRecorder();
        }
        StartupRecorder booting = this.recorder;
        try {
            boot(booting);
            report(booting);
        } catch (RuntimeException | Error e) {
            bootFailed(e);
            stopFailedBoot();
            throw e;
        }

        // Shutdown hook
        shutdownHook = new Thread(this::shutdown, "vidocq-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);

        long elapsed = System.nanoTime() - startTime;
        long ms = elapsed / 1_000_000;
        long us = (elapsed / 1_000) % 1_000;
        long jvmUptime = ManagementFactory.getRuntimeMXBean().getUptime();
        LOG.log(System.Logger.Level.INFO,
                "Vidocq - Started in " + ms + "." + String.format("%03d", us)
                        + " ms (process running for " + jvmUptime + " ms)");
        return this;
    }

    /**
     * {@link StartupAnomalies#MODULES_TWICE} when the application layer holds modules the boot layer holds too: a
     * trampoline launched from the module path (BUG-20261114-10), or a {@code @VidocqTest} whose JVM has the
     * application on its module path (BUG-20261219-60).
     */
    static void reportModulesTwice(StartupRecorder recorder) {
        VidocqAppLayer.Installation installation = VidocqAppLayer.installation();
        if (installation == null || installation.twice().isEmpty()) {
            return;
        }
        if (VidocqAppLayer.TEST_LAYER_ORIGIN.equals(installation.origin())) {
            recorder.anomaly(StartupAnomalies.MODULES_TWICE, StartupAnomalies.modulesTwiceInTest(installation.twice()),
                    StartupAnomalies.MODULES_TWICE_TEST_HINT, StartupRecorder.CORE);
        } else {
            recorder.anomaly(StartupAnomalies.MODULES_TWICE, StartupAnomalies.modulesTwice(installation.twice()),
                    StartupAnomalies.MODULES_TWICE_HINT, StartupRecorder.CORE);
        }
    }

    /** {@link StartupAnomalies#UNINDEXED_BEANS} for each application module with bean classes and no Vauban index. */
    private static void reportUnindexedBeans(StartupRecorder recorder, Module application) {
        for (Module unindexed : GenerateStamp.beanModulesWithoutIndex(application,
                VidocqAppLayer.installedLayer())) {
            recorder.anomaly(StartupAnomalies.UNINDEXED_BEANS, "The application module " + unindexed.getName()
                    + " has bean classes but no Vauban index (" + GenerateStamp.INDEX + "): it was compiled"
                    + " without Vauban's annotation processor, so its beans are not registered.", "Build it with"
                    + " Maven (mvn process-classes); in an IDE, turn annotation processing on and run its compiler"
                    + " on Java 25 (VS Code: java.jdt.ls.java.home).", StartupRecorder.CORE);
        }
    }

    /**
     * {@link StartupAnomalies#UNDECLARED_PROVIDERS} when the application module lists in {@code META-INF/services}
     * generated providers its descriptor does not declare, as a test or an IDE launch on the module path has it
     * without {@code vidocq:module-provides} (BUG-20261221-52).
     */
    static void reportUndeclaredProviders(StartupRecorder recorder, Module application) {
        var missing = UndeclaredProviders.of(application);
        if (!missing.isEmpty()) {
            recorder.anomaly(StartupAnomalies.UNDECLARED_PROVIDERS,
                    UndeclaredProviders.message(application.getName(), missing), UndeclaredProviders.HINT,
                    StartupRecorder.CORE);
        }
    }

    /** Weaving, container, extensions and audit, each a phase of {@code recorder}. */
    private void boot(StartupRecorder recorder) {
        // vauban#24 load-time weaving (IDE builds): must run before ANY extension code —
        // e.g. Cassini inspects @Path classes in beforeStart, and a bean class loaded
        // before the weaving agent is attached can no longer gain its (ProxyLink)
        // constructor. Vauban's container builder re-runs this as a no-op backstop.
        recorder.begin("weaving");
        var weaving = io.vidocq.vauban.core.weaving.LoadTimeWeaving.prepare(
                Thread.currentThread().getContextClassLoader());
        if (weaving.failure() != null) {
            recorder.anomaly(StartupAnomalies.WEAVING_FAILED, weaving.failure());
        }
        recorder.weaving(CoreSections.weaving(weaving.planned(), weaving.failure() != null,
                VidocqAppLayer.alreadyInLayer()));
        recorder.end();

        // Build CDI container
        recorder.begin("scan");
        VaubanContainerBuilder builder = VaubanContainer.builder()
                .scanClasspath()
                // A test may put an instance behind the client proxies of a bean (@InjectMock): only when the start
                // properties ask for it, as the in-process @VidocqTest does. A deployed application never does.
                .instanceOverrides(instanceOverridesAsked());
        // An application built without vidocq:generate, as an IDE builds it: the beans of a dependency compiled
        // without Vauban's processor are in no index, so the boot scans those archives (#241). Never for an
        // embedded deployment, whose classes come through additionalBeanClassNames.
        if (!embeddedDeployment && GenerateStamp.staleIn(Vidocq.applicationModule())) {
            List<String> archives = new ArrayList<>();
            builder.scanUnprocessedBeanArchives(archive -> archives.add(archive.toString()));
            if (!archives.isEmpty()) {
                recorder.anomaly(StartupAnomalies.GENERATE_SKIPPED, "The application's bean index is not the one"
                        + " vidocq:generate left (" + GenerateStamp.PATH + " missing or stale), as after an IDE build:"
                        + " the boot indexed "
                        + archives.size() + " bean archive(s) that no build step indexed: " + String.join(", ", archives)
                        + ".", "Their beans fall back to reflection. Build with Maven (mvn process-classes) or run"
                        + " the IntelliJ configuration that vidocq:idea writes to index them at build time.",
                        StartupRecorder.CORE);
            }
        }

        // Bean classes in a module the processor never indexed, as an IDE without annotation processing builds it:
        // without beans.xml no scan reaches them, and the application starts without its beans (VAU-APT-005).
        if (!embeddedDeployment) {
            Module application = checkedApplicationModule();
            reportUnindexedBeans(recorder, application);
            reportUndeclaredProviders(recorder, application);
        }
        reportModulesTwice(recorder);

        // Add extra bean classes (e.g. from Arquillian deployment)
        if (additionalBeanClassNames != null) {
            ClassLoader cl = Thread.currentThread().getContextClassLoader();
            for (String className : additionalBeanClassNames) {
                try {
                    builder.addBeanClass(cl.loadClass(className));
                } catch (ClassNotFoundException | LinkageError e) {
                    // A bean class we cannot load or link is skipped, not fatal. This
                    // covers infrastructure classes bundled in a deployment's
                    // WEB-INF/lib (e.g. a TCK harness that packages a Maven resolver)
                    // whose optional transitive references are absent — they are not
                    // application beans, so dropping them must not abort the boot.
                    LOG.log(System.Logger.Level.WARNING,
                            "Skipping bean class that cannot be loaded/linked: " + className + " (" + e + ")");
                }
            }
        }
        recorder.end();

        recorder.begin("beforeStart");
        ContainerCustomizer customizer = new VaubanContainerCustomizer(builder);
        for (VidocqExtension ext : extensions) {
            recorder.step("beforeStart " + nameOf(ext));
            beforeStartCalled++;
            ext.beforeStart(customizer);
        }
        recorder.end();

        recorder.begin("build");
        this.container = builder.build();
        var cdiExtensions = container.extensionsAtStart();
        recorder.cdiExtensions(CoreSections.cdiExtensions(cdiExtensions.frozen(), cdiExtensions.frozenAtBuild(),
                cdiExtensions.ranAtStart(), cdiExtensions.note() != null));
        RefusedRecord.report(cdiExtensions, embeddedDeployment || launchMode() != LaunchMode.PROD,
                RefusedRecord.required(setting(config, RefusedRecord.REQUIRE_KEY), recorder::anomaly), recorder);
        recorder.end();

        // Notify extensions
        recorder.begin("extensions");
        ExtensionContext context = extensionContext();
        for (VidocqExtension ext : extensions) {
            LOG.log(System.Logger.Level.INFO, "Starting extension: {0}", ext.name());
            recorder.step("onStart " + nameOf(ext));
            long started = System.nanoTime();
            ext.onStart(context);
            recorder.onStart(System.nanoTime() - started);
        }
        recorder.end();

        recorder.begin("audit");
        auditConfigKeys(config, extensions, recorder::anomaly);
        recorder.end();
    }

    /** The reader of the bricks that enriched the layer's archives: one per boot, opening nothing when the report is off. */
    private Function<Path, List<String>> enrichedReader() {
        if (enrichedReader == null) {
            enrichedReader = StartupFacts.enrichedReader(collected() != Verbosity.OFF, StartupFacts::enrichedBy);
        }
        return enrichedReader;
    }

    /**
     * Has the contributors write their sections, at every level, then assembles the report of this boot and logs
     * it, unless its level is {@code off}; the report of a boot that went well never fails it. When it cannot be
     * written, the boot still keeps a report, with what its header knows and no section.
     */
    private void report(StartupRecorder recorder) {
        try {
            recorder.begin("report");
            StartupContributors.Contributed contributed = StartupContributors.contribute(extensions,
                    Thread.currentThread().getContextClassLoader(), collected(), launchMode(), beanManager(),
                    recorder);
            reportContributors.set(contributed.contributors());
            List<Section> sections = new ArrayList<>(StartupFacts.coreSections(recorder.weaving(),
                    recorder.cdiExtensions(), config, extensions, recorder.onStartNanos(), null,
                    DisplayPaths.current(), enrichedReader()));
            sections.addAll(contributed.sections());
            String runtime = runtime();
            recorder.end();
            StartupReport report = recorder.report(launchMode(), launchReason(), verbosity, runtime, sections, null);
            startupReport.set(report);
            StartupRecorder.log(report);
        } catch (RuntimeException | LinkageError e) {
            StartupRecorder.skipped(e);
            if (startupReport.get() == null) {
                // a report with no section has no contributor to offer either
                reportContributors.set(List.of());
                startupReport.set(headerOnly(recorder));
            }
        }
        publishView();
    }

    /**
     * Publishes the read-only view of the report of this boot, which the extensions are waiting for. Never throws:
     * a view that cannot be built leaves the extensions without a report, never the boot without its start.
     */
    private void publishView() {
        StartupReport report = startupReport.get();
        if (report == null) {
            return;
        }
        try {
            reportView.set(new CoreStartupReportView(report, reportContributors.get()));
        } catch (RuntimeException | LinkageError unpublished) {
            LOG.log(System.Logger.Level.DEBUG, "Startup report not offered to the extensions", unpublished);
        }
    }

    /** The view of the report of this boot, once it is written and until the boot stops. */
    private Optional<StartupReportView> publishedView() {
        return Optional.ofNullable(reportView.get());
    }

    /**
     * The report of a boot that went well but whose report could not be written: the launch, the level, the
     * phases and the anomalies, no section; {@code null} if even that cannot be had. Never throws.
     */
    private StartupReport headerOnly(StartupRecorder recorder) {
        try {
            recorder.end();
            return recorder.report(launchMode(), launchReason(), verbosity, runtimeOrNull(), List.of(), null);
        } catch (RuntimeException | LinkageError _) {
            return null;
        }
    }

    /** {@link #runtime()}, or {@code null} when it cannot be had. */
    private String runtimeOrNull() {
        try {
            return runtime();
        } catch (RuntimeException | LinkageError _) {
            return null;
        }
    }

    /**
     * Logs the failure of this boot, with its partial report, before the caller rethrows {@code failure}.
     * Never throws: nothing may hide the failure itself.
     */
    private void bootFailed(Throwable failure) {
        StartupRecorder current = this.recorder;
        if (current == null) {
            return;
        }
        try {
            String failed = current.failing();
            List<Section> sections = StartupFacts.coreSections(current.weaving(), current.cdiExtensions(), config,
                    extensions, current.onStartNanos(), failed, DisplayPaths.current(), enrichedReader());
            StartupReport partial = current.report(launchMode(), launchReason(), verbosity, runtime(), sections, failed);
            startupReport.set(partial);
            StartupRecorder.logFailure(partial, System.nanoTime() - startTime, failure);
        } catch (RuntimeException | LinkageError _) {
            // the failure of the boot is what matters, and the caller rethrows it untouched
        }
    }

    /**
     * Stops what a boot that failed in {@link #start()} started: the {@code onStop} of every extension whose
     * {@code beforeStart} was called, the one that failed included, in reverse order, then the container if it was
     * built. The bootstrap then counts as stopped, so a later {@link #shutdown()} stops nothing twice. Never throws:
     * the caller rethrows the failure of the boot, which nothing may hide.
     */
    private void stopFailedBoot() {
        try {
            List<VidocqExtension> started = extensions.subList(0, Math.min(beforeStartCalled, extensions.size()));
            if (!started.isEmpty() || container != null) {
                LOG.log(System.Logger.Level.INFO, "Vidocq - Stopping what the failed boot started");
            }
            stopInReverse(started);
            if (container != null) {
                closeContainerOfFailedBoot();
            }
        } catch (RuntimeException | LinkageError unstopped) {
            LOG.log(System.Logger.Level.ERROR, "Error stopping the failed boot", unstopped);
        } finally {
            endConfiguration();
            shutdownLatch.countDown();
        }
    }

    /** Closes the container a failed boot built; a failure is logged. */
    private void closeContainerOfFailedBoot() {
        try {
            container.close();
        } catch (RuntimeException | LinkageError e) {
            LOG.log(System.Logger.Level.ERROR, "Error closing the container of the failed boot", e);
        }
    }

    /** Calls the {@code onStop} of each of {@code extensions}, last first; one that fails is logged. */
    private static void stopInReverse(List<VidocqExtension> extensions) {
        List<VidocqExtension> started = new ArrayList<>(extensions);
        for (VidocqExtension ext : started.reversed()) {
            try {
                ext.onStop();
            } catch (Exception | LinkageError e) {
                LOG.log(System.Logger.Level.ERROR, "Error stopping extension: " + nameOf(ext), e);
            }
        }
    }

    /**
     * The report of this boot, at every level, {@code off} included: complete once {@link #start()} returned,
     * partial, with its {@link StartupReport#failedPhase() failed phase}, once a phase failed; empty before. A
     * boot that went well but whose report could not be written keeps its header facts, with no section.
     */
    Optional<StartupReport> startupReport() {
        return Optional.ofNullable(startupReport.get());
    }

    /**
     * Runs {@code task} when this boot stops, whoever stops it (the dev reload loop, the JVM hook, {@link
     * Vidocq#shutdown()}), before any extension stops, while the application still serves requests: the dev reload
     * loop tells the {@code -dev} companions there. A task that fails is logged, and the stop goes on.
     *
     * @return this bootstrap
     */
    VidocqBootstrap beforeStop(Runnable task) {
        this.beforeStop = task;
        return this;
    }

    /**
     * Runs {@code task} when this boot stops, after {@link #beforeStop(Runnable)} and before any extension stops, so
     * that what the task ends still has its data source, its server and its configuration: {@code Vidocq.run}
     * destroys there the {@code @Dependent} instance of the application class it asked the container for, whose
     * {@code @PreDestroy} then runs (BUG-20261117-12). A task that fails is logged, and the stop goes on.
     */
    void releaseOnStop(Runnable task) {
        releaseOnStop.add(task);
    }

    /** Boots {@code extensions} instead of those the {@link java.util.ServiceLoader} finds: for tests. */
    VidocqBootstrap extensions(List<VidocqExtension> extensions) {
        this.givenExtensions = List.copyOf(extensions);
        return this;
    }

    /**
     * The Vidocq version and the JVM for the {@code vidocq} line of the detailed report: those of the banner
     * when it printed its identity, else read when the report is detailed or the dev console shows it.
     */
    private String runtime() {
        Optional<StartupIdentity> identity = StartupBanner.emittedIdentity();
        if (identity.isPresent()) {
            return CoreSections.runtime(identity.get().vidocq().version(), identity.get().javaVersion());
        }
        if (collected() != Verbosity.DETAILED) {
            return null;
        }
        return CoreSections.runtime(BuildInfo.ofClass(StartupBanner.class).version(), Runtime.version().toString());
    }

    /** The bean manager of the container the contributors read, or {@code null} when it cannot be had. */
    private BeanManager beanManager() {
        try {
            return container == null ? null : container.getBeanManager();
        } catch (RuntimeException | LinkageError _) {
            return null;
        }
    }

    /** Why this boot has its launch mode, as the report's header prints it. */
    private String launchReason() {
        LaunchModeResolver.Resolution resolution = launch == null ? null : launch.launchMode();
        if (resolution == null) {
            return CoreSections.launchReason(null, false);
        }
        return CoreSections.launchReason(resolution.reason(), LaunchModeResolver.MODE_KEY.equals(resolution.reason()));
    }

    /** The name of {@code extension}, its class name when it has none it can give. */
    static String nameOf(VidocqExtension extension) {
        try {
            String name = extension.name();
            return name != null ? name : extension.getClass().getName();
        } catch (RuntimeException _) {
            return extension.getClass().getName();
        }
    }

    /**
     * The launch of this boot: its {@link LaunchModeResolver resolved mode} and its debugger. Never
     * fails the boot: a launch that cannot be read has no mode, which the extensions see as
     * {@code prod}, and the banner shows what it knows. That fallback is a WARNING with its cause, never
     * a DEBUG line nobody sees: a dev launch silently running as {@code prod} would be a mystery.
     */
    private StartupBanner.Launch resolveLaunch(VidocqConfig config) {
        try {
            return StartupBanner.launch(config, bannerOverride, embeddedDeployment,
                    Vidocq.applicationModule(), VidocqAppLayer.installedLayer());
        } catch (RuntimeException | LinkageError e) {
            LOG.log(System.Logger.Level.WARNING, "Launch mode not resolved, this boot runs as prod", e);
            return new StartupBanner.Launch(bannerOverride, embeddedDeployment, false, null, null, null, null, null);
        }
    }

    /**
     * The value of {@code key}, stripped, or {@code null} when it is unset or cannot be read. A value
     * {@code valid} rejects is reported as {@code VIDOCQ-CFG-001}; the resolvers then read it as
     * {@code auto}.
     */
    private static String checkedSetting(VidocqConfig config, String key, Predicate<String> valid, String accepted,
                                         BiConsumer<String, String> anomalies) {
        String value = setting(config, key);
        if (!valid.test(value)) {
            anomalies.accept(StartupAnomalies.INVALID_VALUE, StartupAnomalies.invalidValue(key, value, accepted));
        }
        return value;
    }

    /** The value of {@code key}, stripped, or {@code null} when it is unset, blank or cannot be read. */
    private static String setting(VidocqConfig config, String key) {
        try {
            return config == null ? null
                    : config.getValue(key).map(String::strip).filter(v -> !v.isEmpty()).orElse(null);
        } catch (RuntimeException _) {
            return null;
        }
    }

    /** Lets the next {@link #configure()} be the first boot of the JVM again. */
    static void forgetEarlierBoots() {
        BOOTED.set(false);
    }

    /**
     * How much the startup report of this boot shows: {@link Verbosity#OFF} before {@link #configure()}.
     * An embedded deployment shows nothing unless {@code vidocq.startup.report} asks for it.
     */
    Verbosity verbosity() {
        return verbosity;
    }

    /**
     * The level the contributors of this boot write at: {@code detailed} while the dev console is on, since it
     * shows every row whatever the report logs, the level of the report otherwise.
     */
    Verbosity collected() {
        return launch != null && launch.devConsole() != null ? Verbosity.DETAILED : verbosity;
    }

    /** The launch mode of this boot: {@code prod} before {@link #configure()}, or when it could not be read. */
    LaunchMode launchMode() {
        return launch == null || launch.launchMode() == null ? LaunchMode.PROD : launch.launchMode().mode();
    }

    /**
     * What a process snapshot must let go of, in start order: the application layer first, which every extension's
     * classes come through, then the extensions that are {@link Suspendable}, with the application's own
     * {@code Checkpoint} and {@code Restore} events before the first one at {@link Suspendable#APPLICATION_PRIORITY} or
     * above (Vidocq/vidocq#496).
     */
    private List<Suspendable> suspendables() {
        List<Suspendable> all = new java.util.ArrayList<>();
        all.add(new AppLayerSuspendable(VidocqAppLayer::installedLoader));
        Suspendable application = new ApplicationSuspendable(() -> container);
        boolean placed = false;
        for (VidocqExtension extension : extensions) {
            if (extension instanceof Suspendable suspendable) {
                if (!placed && extension.priority() >= Suspendable.APPLICATION_PRIORITY) {
                    all.add(application);
                    placed = true;
                }
                all.add(suspendable);
            }
        }
        if (!placed) {
            all.add(application);
        }
        return all;
    }

    /** The context every extension's {@code onStart} receives. */
    ExtensionContext extensionContext() {
        return new ExtensionContextImpl(container, configuration, config, launchMode(), this::publishedView,
                suspendables(), Optional.ofNullable(devHandover));
    }

    /**
     * Hands this boot the store of the reload loop of {@code vidocq:dev}, through which its extensions pass state to
     * the next boot of the JVM (session handover design §2). No other boot has one.
     */
    VidocqBootstrap devHandover(DevHandoverStore store) {
        this.devHandover = store;
        return this;
    }

    /**
     * Warns about every configured {@code vidocq.*} key that nothing consumes, neither the core nor a
     * loaded extension ({@code VIDOCQ-CFG-003}).
     *
     * <p>Such a key is applied by nobody: the application silently keeps the default, and the
     * mistake stays invisible whenever the configured value happens to <em>be</em> the default —
     * how a documented {@code vidocq.http.port} sat inert in real applications for weeks
     * (Vidocq/chappe#7). Reporting is best-effort and never fails the boot: an audit that fails is a
     * warning of its own ({@code VIDOCQ-CFG-002}).
     */
    static void auditConfigKeys(VidocqConfig config, List<VidocqExtension> extensions) {
        auditConfigKeys(config, extensions, new StartupRecorder()::anomaly);
    }

    /**
     * {@link #auditConfigKeys(VidocqConfig, List)}, each anomaly handed to {@code anomalies} to be logged: a
     * {@link StartupRecorder}, which cleans the key names and the failure the messages quote.
     */
    static void auditConfigKeys(VidocqConfig config, List<VidocqExtension> extensions,
                                BiConsumer<String, String> anomalies) {
        try {
            Set<String> declared = declaredConfigKeys(extensions);
            for (String key : ConfigKeyAudit.unconsumedKeys(config.getPropertyNames(), declared)) {
                anomalies.accept(StartupAnomalies.UNREAD_KEY, ConfigKeyAudit.messageFor(key, declared));
            }
            auditEmptyValues(config, anomalies);
            auditVariables(config, declared, anomalies);
        } catch (RuntimeException e) {
            anomalies.accept(StartupAnomalies.AUDIT_FAILED, "Configuration key audit failed: " + e
                    + "; keys that nothing reads are not reported");
        }
    }

    /**
     * Warns about every {@code vidocq.*} key the boot read while it was set and empty ({@code VIDOCQ-CFG-004}).
     * MicroProfile Config reads it as a key that is not set, so its default applies and the value of a source below
     * is erased: what a variable left empty by a compose file does to {@code vidocq.pool.xa}, without a word.
     */
    private static void auditEmptyValues(VidocqConfig config, BiConsumer<String, String> anomalies) {
        if (config instanceof VidocqConfigImpl recorded) {
            recorded.emptyValuesRead().forEach((key, source) -> anomalies.accept(StartupAnomalies.EMPTY_VALUE,
                    "Configuration key '" + key + "' is set and empty in " + source
                            + ": it is read as not set, so its default applies"));
        }
    }

    /**
     * Warns about every environment variable that declares a pool, a mount or another named thing that no key names:
     * nothing asked for it ({@link EnvironmentVariableAudit}).
     */
    private static void auditVariables(VidocqConfig config, Set<String> declared,
                                       BiConsumer<String, String> anomalies) {
        if (config instanceof VidocqConfigImpl recorded) {
            Set<String> known = new HashSet<>(declared);
            known.addAll(recorded.endRecordOfLookups());
            ClassLoader context = Thread.currentThread().getContextClassLoader();
            ClassLoader loader = context == null ? VidocqBootstrap.class.getClassLoader() : context;
            EnvironmentVariableAudit.messages(config.getPropertyNames(), known, loader)
                    .forEach(message -> anomalies.accept(StartupAnomalies.UNREAD_KEY, message));
        }
    }

    /** The keys the core itself reads, audited like the extensions' {@code configKeys()}. */
    static Set<String> declaredConfigKeys(List<VidocqExtension> extensions) {
        Set<String> declared = new HashSet<>(CORE_CONFIG_KEYS);
        for (VidocqExtension ext : extensions) {
            declared.addAll(ext.configKeys());
        }
        return declared;
    }

    /**
     * Blocks the current thread until the server stops.
     */
    public void awaitShutdown() {
        try {
            shutdownLatch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            shutdown();
        }
    }

    /**
     * Waits up to {@code timeoutMillis} for {@link #shutdown()} to complete. Returns
     * {@code true} when the runtime is down — used by the dev-mode hot-reload loop to
     * poll for a reload signal while still honouring a normal shutdown.
     */
    public boolean awaitShutdown(long timeoutMillis) {
        try {
            return shutdownLatch.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return true;
        }
    }

    /**
     * Stops the extensions in reverse start order, closes the container and releases {@link #awaitShutdown()}.
     * Idempotent and safe to race: the JVM hook, the reload loop and {@link Vidocq#shutdown()} may all call it, the
     * first caller stops, the others wait for that stop to complete (so a JVM that exits after its hook never cuts a
     * stop short), and a call made by the stopping thread itself, from an {@code onStop} or a {@code Shutdown}
     * observer, returns at once. A call made by the thread that is booting (an {@code onStart}, a {@code Startup}
     * observer) is remembered and honoured as soon as {@link #start()} completes; a call made by another thread
     * while the boot runs waits for the boot to complete first.
     *
     * <p>A failure of the container's close, the only part of the stop that can throw (an extension's failing
     * {@code onStop} is logged and the stop goes on), is logged at ERROR, releases {@link #awaitShutdown()} all the
     * same, and reaches the caller that ran the stop; the callers that waited for it return normally.
     */
    @SuppressWarnings("ReferenceEquality") // which thread boots or stops: identity of the current thread
    public void shutdown() {
        if (shutdownLatch.getCount() == 0) {
            return; // idempotent — the JVM hook and the reload loop may both call this
        }
        Thread self = Thread.currentThread();
        Thread booting = booter.get();
        if (booting == self) {
            stopRequested = true;
            return;
        }
        if (booting != null) {
            bootFinished.join();
            if (shutdownLatch.getCount() == 0) {
                return; // the boot failed and stopped what it started
            }
        }
        if (!stopper.compareAndSet(null, self)) {
            if (stopper.get() != self) {
                stopFinished.join();
            }
            return;
        }
        try {
            stop();
            LOG.log(System.Logger.Level.INFO, "Vidocq - Stopped");
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "Vidocq - Stop failed", e);
            throw e;
        } finally {
            // released even when the container fails to close, so nobody waits for ever
            endConfiguration();
            shutdownLatch.countDown();
            stopFinished.complete(null);
        }
    }

    private void stop() {
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException _) {
                // called FROM the hook — nothing to deregister
            }
        }
        LOG.log(System.Logger.Level.INFO, "Vidocq - Shutting down");
        // what the report offered the extensions goes first: nothing reads it from a boot being torn down
        reportView.set(null);
        reportContributors.set(List.of());
        try {
            beforeStop.run();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Vidocq - the task before the stop failed: " + e);
        }

        for (Runnable task : releaseOnStop) {
            try {
                task.run();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Vidocq - the release of the application's instance failed: " + e);
            }
        }
        releaseOnStop.clear();

        // Stop extensions in reverse order
        stopInReverse(extensions);

        // Close CDI container
        if (container != null) {
            container.close();
        }
    }

    /** Whether the start properties say {@link #INSTANCE_OVERRIDES}{@code =true}, in any case. */
    private static boolean instanceOverridesAsked() {
        String value = StartProperties.current().get(INSTANCE_OVERRIDES);
        return value != null && "true".equalsIgnoreCase(value.strip());
    }
}
