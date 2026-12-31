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

import io.vidocq.runtime.core.commonpool.CommonPoolThreadFactory;
import io.vidocq.jakartaee.vauban.classloader.VaubanLayerFactory;
import io.vidocq.jakartaee.vauban.classloader.spi.PluginContext;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Universal-loader launch mode (Vauban class-loader study, M2): when
 * {@value #APP_PATH_PROPERTY} is set, the application archives are NOT on the JVM module
 * path — the runtime resolves them into a child module layer whose defining loader is the
 * {@code VaubanClassLoader}, so every application class flows through the source and
 * transformer plugins (sjar decryption, cdi-proxifier weaving) at definition. Exports and
 * opens keep being enforced inside the child layer.
 *
 * <p>Must run before anything else touches application classes — it is the first call of
 * {@link Vidocq#main}; extensions, configuration sources and the container all resolve
 * application classes and resources through the context class loader installed here.
 *
 * <pre>{@code
 * java -p <runtime modules> --add-modules ALL-MODULE-PATH \
 *      -Dvidocq.app.path=app/target/classes:libs/extra.jar \
 *      -m io.vidocq.runtime.core/io.vidocq.runtime.core.Vidocq
 * }</pre>
 *
 * <p>An application {@code main} class (inside the layer) can be named with
 * {@value #APP_MAIN_PROPERTY}: {@link Vidocq#main} then delegates to it after installing
 * the layer — and when that main calls {@code Vidocq.main} back (the usual pattern), the
 * second {@link #installIfConfigured()} is a no-op and the regular boot proceeds.
 */
public final class VidocqAppLayer {

    /** {@code File.pathSeparator}-separated application archives (jars, dirs, sjars). */
    public static final String APP_PATH_PROPERTY = "vidocq.app.path";
    /** Binary name of an application main class to run once the layer is installed. */
    public static final String APP_MAIN_PROPERTY = "vidocq.app.main";
    /**
     * Name of the application's module when the runtime's own main was launched: the module the banner and the
     * startup report name. A name, which loads nothing: the application comes from {@value #APP_PATH_PROPERTY}, or,
     * in a launch with the layer switched off ({@value LayerSplit#OFF_PROPERTY}, a jlink image, Vidocq/vidocq#580),
     * from the boot layer where the JVM resolved it. {@link Vidocq#main} refuses it with neither
     * ({@link #checkModuleLaunch()}).
     */
    public static final String APP_MODULE_PROPERTY = "vidocq.app.module";

    private static final System.Logger LOG = System.getLogger(VidocqAppLayer.class.getName());

    /** The layer installed by this JVM, kept for {@link #runAppMainIfConfigured}. */
    private static final AtomicReference<VaubanLayerFactory.AppLayer> INSTALLED = new AtomicReference<>();
    /** The context loader that was active before the layer install (reload restores it). */
    private static final AtomicReference<ClassLoader> PARENT_LOADER_BEFORE_INSTALL = new AtomicReference<>();
    /** How the installed layer was found, for the startup report; {@code null} without a layer. */
    private static final AtomicReference<Installation> INSTALLATION = new AtomicReference<>();
    /** The application's module in the installed test layer; {@code null} without one. */
    private static final AtomicReference<Module> TEST_MODULE = new AtomicReference<>();

    /**
     * How the application layer was found, as the startup report prints it: strings only, so that the
     * report keeps nothing of a layer the dev reload tears down.
     *
     * @param origin   {@value #APP_PATH_PROPERTY}, or {@code boot-layer detection from <module>}
     * @param archives the archives resolved into the layer, as they were given
     * @param listed   whether {@code origin} is the property that lists {@code archives}
     * @param pinned   the modules kept in the parent layer by a pin, and why
     * @param twice    the modules of the layer that the boot layer holds too, by name: those of a trampoline launched
     *                 from the module path, as an IDE runs it (BUG-20261114-10); empty otherwise
     */
    record Installation(String origin, List<String> archives, boolean listed,
            java.util.Map<String, String> pinned, List<String> twice) {

        Installation {
            archives = List.copyOf(archives);
            pinned = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(pinned));
            twice = List.copyOf(twice);
        }

        Installation(String origin, List<String> archives, boolean listed, java.util.Map<String, String> pinned) {
            this(origin, archives, listed, pinned, List.of());
        }
    }

    private VidocqAppLayer() {}

    /**
     * The warning of a launch whose common pool started before the application layer, with the JDK's thread
     * factory: its workers miss the application's classes and resources.
     */
    static final String COMMON_POOL_WARNING = "The common pool of the JVM started before the application layer, with"
            + " the JDK's thread factory: CompletableFuture.supplyAsync, the parallel streams and every task of that"
            + " pool run with the JVM's class loader and miss the application's resources and services. Launch with -D"
            + CommonPoolThreadFactory.PROPERTY + "=" + CommonPoolThreadFactory.class.getName() + ", as the Vidocq"
            + " launchers do (BUG-20261118-93).";

    /**
     * Tears the current application layer down so the next {@link #installIfConfigured()}
     * resolves a fresh one over the (recompiled) archives — the dev-mode hot reload.
     * The old layer's classes become collectable once the new container drops the last
     * reference; its archive readers are closed here.
     */
    static void resetForReload() {
        var layer = INSTALLED.get();
        if (layer == null) {
            return;
        }
        INSTALLED.set(null);
        INSTALLATION.set(null);
        Thread.currentThread().setContextClassLoader(PARENT_LOADER_BEFORE_INSTALL.get());
        // The workers of the common pool outlive the layer: they leave it, and hold it no longer.
        CommonPoolThreadFactory.useLoader(PARENT_LOADER_BEFORE_INSTALL.get());
        try {
            int drivers = LayerJdbcDrivers.deregister(layer);
            if (drivers > 0) {
                LOG.log(System.Logger.Level.INFO, "Hot reload: deregistered " + drivers
                        + " JDBC driver(s) of the previous application layer");
            }
        } catch (ReflectiveOperationException | IOException | RuntimeException | LinkageError e) {
            LOG.log(System.Logger.Level.WARNING, "Hot reload: the JDBC drivers of the previous application layer"
                    + " could not be deregistered, and keep it in memory: " + e);
        }
        var threads = LayerThreads.holding(layer.loader());
        if (!threads.isEmpty()) {
            // The mode the installed layer was built under: the launch sets the property, nothing changes it later.
            LayerSplit.Mode mode;
            try {
                mode = LayerSplit.Mode.of(System.getProperty(LayerSplit.MODE_PROPERTY));
            } catch (IllegalArgumentException _) {
                mode = LayerSplit.Mode.CLASSES;
            }
            LOG.log(System.Logger.Level.WARNING, leakedThreadsWarning(threads, mode));
        }
        try {
            layer.loader().close();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "Closing the old layer loader failed: " + e);
        }
    }

    /** The origin of a test layer, as the startup report names it. */
    static final String TEST_LAYER_ORIGIN = "test layer";

    /**
     * Installs the layer of an in-process test, as {@link #installIfConfigured()} installs the application's: the
     * installed layer, the context class loader and the loader of the common pool. A test layer replaces the test layer
     * installed before it without closing it: its owner does.
     *
     * @param module the application's module in that layer, the one {@link #testModule()} gives while it is installed
     * @param roots the outputs merged into the layer's module, for the startup report
     * @throws IllegalStateException when a layer that is not a test layer is installed
     */
    static synchronized void installTest(VaubanLayerFactory.AppLayer layer, Module module, List<Path> roots) {
        var installed = INSTALLED.get();
        var found = INSTALLATION.get();
        if (installed != null && (found == null || !TEST_LAYER_ORIGIN.equals(found.origin()))) {
            throw new IllegalStateException("An application layer is already installed ("
                    + (found == null ? "unknown origin" : found.origin()) + "): a @VidocqTest cannot boot over it");
        }
        if (installed == null) {
            PARENT_LOADER_BEFORE_INSTALL.set(Thread.currentThread().getContextClassLoader());
        }
        INSTALLED.set(layer);
        // The test JVM put the application on its module path, as IntelliJ IDEA does: the layer below holds what the
        // test layer holds, and the startup warns of it (VIDOCQ-LAY-001, BUG-20261219-60).
        var names = layer.layer().modules().stream().map(Module::getName).toList();
        var twice = layer.layer().parents().stream()
                .flatMap(parent -> twice(names, parent).stream())
                .distinct()
                .sorted()
                .toList();
        INSTALLATION.set(new Installation(TEST_LAYER_ORIGIN, roots.stream().map(Path::toString).toList(), false,
                java.util.Map.of(), twice));
        TEST_MODULE.set(module);
        Thread.currentThread().setContextClassLoader(layer.loader());
        CommonPoolThreadFactory.useLoader(layer.loader());
    }

    /**
     * The parent loader of a new test layer: the context class loader of before the first test layer while one is
     * installed, so that a layer never delegates to another; the current context class loader otherwise.
     */
    static synchronized ClassLoader parentLoaderForTest() {
        var found = INSTALLATION.get();
        if (INSTALLED.get() != null && found != null && TEST_LAYER_ORIGIN.equals(found.origin())) {
            return PARENT_LOADER_BEFORE_INSTALL.get();
        }
        return Thread.currentThread().getContextClassLoader();
    }

    /**
     * Uninstalls the layer of an in-process test when it is the installed one, and restores the context class loader
     * and the loader of the common pool of before the first test layer. Does not close it: its owner does.
     */
    static synchronized void uninstallTest(VaubanLayerFactory.AppLayer layer) {
        if (!INSTALLED.compareAndSet(layer, null)) {
            return;
        }
        INSTALLATION.set(null);
        TEST_MODULE.set(null);
        Thread.currentThread().setContextClassLoader(PARENT_LOADER_BEFORE_INSTALL.get());
        CommonPoolThreadFactory.useLoader(PARENT_LOADER_BEFORE_INSTALL.get());
    }

    /**
     * The reload warning for the threads that still hold the previous layer. The hint to pin their library applies
     * only to a layer built under {@code all}: under {@code classes} the libraries already live in the parent layer.
     */
    static String leakedThreadsWarning(List<String> threads, LayerSplit.Mode mode) {
        return "Hot reload: " + threads.size() + " thread(s) still hold the previous application layer after"
                + " shutdown and keep it in memory: " + String.join(", ", threads) + ". Stop them when the application"
                + " stops" + (mode == LayerSplit.Mode.ALL
                        ? ", or keep their library in the parent layer with vidocq.app.layer.keep."
                        : ".");
    }

    /**
     * Creates the application layer and installs its loader as the context class loader
     * when {@value #APP_PATH_PROPERTY} is set. Returns {@code true} when the layer was
     * installed by THIS call — {@code false} when the property is absent or the layer is
     * already in place (a {@code VaubanClassLoader} already sits in the context-loader
     * chain), which is what makes application mains calling {@code Vidocq.main} back
     * re-entrant.
     */
    public static boolean installIfConfigured() {
        var property = System.getProperty(APP_PATH_PROPERTY, "").strip();
        if (property.isEmpty()) {
            return false;
        }
        if (alreadyInLayer()) {
            return false;
        }
        List<Path> paths = Arrays.stream(property.split(File.pathSeparator))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .map(Path::of)
                .toList();
        var parentLayer = VidocqAppLayer.class.getModule().getLayer();
        if (parentLayer == null) {
            // class-path launch — the runtime lives in the unnamed module
            parentLayer = ModuleLayer.boot();
        }
        return installLayer(paths, parentLayer, APP_PATH_PROPERTY + "=" + property,
                new Installation(APP_PATH_PROPERTY, paths.stream().map(Path::toString).toList(), true,
                        LayerSplit.decodePinned(System.getProperty(LayerSplit.PINNED_PROPERTY))));
    }

    /**
     * The trampoline path ({@code Vidocq.run()} from a plain IDE launch): the caller's
     * module was resolved into the boot layer together with the rest of the application.
     * This re-resolves the application archives, chosen by {@link #applicationPaths}, into a
     * fresh Vauban layer. Module names deliberately shadow their boot-layer twins.
     */
    static boolean installFromBootLayer(Class<?> caller) {
        if (!installFromBootLayer(caller.getModule())) {
            return false;
        }
        // The launch put the application on the module path, as an IDE does: the boot layer keeps what the layer now
        // holds, and the startup warns of it (VIDOCQ-LAY-001, BUG-20261114-10).
        INSTALLATION.updateAndGet(found -> new Installation(found.origin(), found.archives(), found.listed(),
                found.pinned(), twice(INSTALLED.get().moduleNames(), caller.getModule().getLayer())));
        return true;
    }

    /** The modules among {@code names} that {@code layer} holds too, sorted. */
    static List<String> twice(java.util.Collection<String> names, ModuleLayer layer) {
        return names.stream().filter(name -> layer.findModule(name).isPresent()).sorted().toList();
    }

    /**
     * Checks a launch of the runtime's own main: {@value #APP_MODULE_PROPERTY} names the application's module, it does
     * not load it. The launch hands the application over with {@value #APP_PATH_PROPERTY}, as the launchers of
     * {@code vidocq:package}, {@code vidocq:run} and {@code @VidocqIntegrationTest} do, or switches the layer off
     * ({@value LayerSplit#OFF_PROPERTY}), as a jlink image does. A launch with the name alone resolved the module into
     * the boot layer from the module path: the runtime's main loaded it a second time into an application layer, and
     * the startup did not warn of it as it does for a trampoline (BUG-20261118-06, Vidocq/vidocq#663).
     *
     * @throws IllegalStateException when the property names a module and the launch has neither
     */
    static void checkModuleLaunch() {
        var name = System.getProperty(APP_MODULE_PROPERTY, "").strip();
        if (name.isEmpty() || !System.getProperty(APP_PATH_PROPERTY, "").isBlank()
                || Boolean.getBoolean(LayerSplit.OFF_PROPERTY)) {
            return;
        }
        var failure = new IllegalStateException(LAYER_FAILURE + " (" + APP_MODULE_PROPERTY + "=" + name + "): "
                + APP_MODULE_PROPERTY + " names the application's module, it does not load it. Hand the application"
                + " to the runtime with -D" + APP_PATH_PROPERTY + "=<its jars and directories>, off the module path,"
                + " as the launchers of vidocq:package and vidocq:run do, or run it in one layer with -D"
                + LayerSplit.OFF_PROPERTY + "=true");
        LOG.log(System.Logger.Level.WARNING, failureLine(failure));
        throw failure;
    }

    private static boolean installFromBootLayer(Module callerModule) {
        if (alreadyInLayer()) {
            return false;
        }
        var callerLayer = callerModule.getLayer();
        if (!callerModule.isNamed() || callerLayer == null) {
            return false; // class-path launch — nothing to re-layer, agent net applies
        }
        var pinned = new java.util.LinkedHashMap<String, String>();
        var paths = applicationPaths(callerLayer.configuration(), callerModule.getName(),
                System.getProperty(LayerSplit.MODE_PROPERTY),
                LayerSplit.patterns(System.getProperty(LayerSplit.KEEP_PROPERTY)), pinned,
                message -> LOG.log(System.Logger.Level.WARNING, message));
        if (paths.isEmpty()) {
            return false;
        }
        String origin = "boot-layer detection from " + callerModule.getName();
        return installLayer(paths, callerLayer, origin,
                new Installation(origin, paths.stream().map(Path::toString).toList(), false, pinned));
    }

    /**
     * The {@code file:} locations of the modules of {@code configuration} to re-layer for an
     * application whose trampoline lives in {@code callerModule}: Vauban's re-layer policy, the
     * one of its Java SE launcher, with the Vidocq bricks kept as well and the caller as a root.
     * A CDI-agnostic library that only the application reads moves with it, so the Vauban loader
     * can place the client proxies that must live in its packages (vauban#53).
     */
    static List<Path> applicationPaths(java.lang.module.Configuration configuration,
            String callerModule) {
        return VaubanLayerFactory.applicationPaths(configuration, RUNTIME_MODULE_PREFIXES,
                java.util.Set.of(callerModule));
    }

    /**
     * The trampoline's re-layer policy for the value of {@value LayerSplit#MODE_PROPERTY}: {@code all} when it is
     * unset ({@link LayerSplit.Mode#DEFAULT}). A launch that left the default alone and where {@code all} cannot be
     * honoured (a pinned module reads the application, a module cannot be read) falls back to {@code classes}, and
     * says so through {@code warn}; a launch that asked for {@code all} fails, as before.
     *
     * @param pinnedOut receives the pinned modules and why, under {@code all}
     * @param warn      receives the warning of a fallback
     */
    static List<Path> applicationPaths(java.lang.module.Configuration configuration, String callerModule,
            String modeValue, List<String> keepPatterns, java.util.Map<String, String> pinnedOut,
            java.util.function.Consumer<String> warn) {
        var mode = LayerSplit.Mode.of(modeValue);
        try {
            return applicationPaths(configuration, callerModule, mode, keepPatterns, pinnedOut);
        } catch (IllegalStateException e) {
            if (LayerSplit.requested(modeValue)) {
                throw e;
            }
            pinnedOut.clear();
            warn.accept("vidocq.app.layer=all, the default, cannot split this launch (" + e.getMessage()
                    + "). Falling back to vidocq.app.layer=classes: the libraries stay in the boot layer."
                    + " Fix the cause, or set -Dvidocq.app.layer=classes to silence this.");
            return applicationPaths(configuration, callerModule);
        }
    }

    /**
     * The trampoline's re-layer policy under {@code mode}: {@link LayerSplit.Mode#CLASSES} is the policy of
     * {@link #applicationPaths(java.lang.module.Configuration, String)}; {@link LayerSplit.Mode#ALL} keeps the
     * {@link LayerSplit} parent layer and Vauban's own rules (automatic modules stay: re-created next to their boot
     * twin they would not resolve) and moves everything else.
     *
     * @param pinnedOut receives the pinned modules and why, under {@code ALL}
     */
    static List<Path> applicationPaths(java.lang.module.Configuration configuration, String callerModule,
            LayerSplit.Mode mode, List<String> keepPatterns, java.util.Map<String, String> pinnedOut) {
        if (mode == LayerSplit.Mode.CLASSES) {
            return applicationPaths(configuration, callerModule);
        }
        var candidates = new java.util.ArrayList<LayerSplit.Candidate>();
        for (var resolved : configuration.modules()) {
            var location = resolved.reference().location()
                    .filter(uri -> "file".equals(uri.getScheme())).map(Path::of).orElse(null);
            if (location == null) {
                // A module of a jlink image sits in the runtime image (jrt:): Vauban re-layers it from there, so the
                // rule must see it, or the runtime's own modules would be taken for the application's.
                candidates.add(new LayerSplit.Candidate(resolved.reference().descriptor(),
                        Path.of("/" + resolved.name()), null, List.of()));
                continue;
            }
            try {
                candidates.add(LayerSplit.candidate(location, null));
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read the module " + resolved.name(), e);
            }
        }
        var split = LayerSplit.split(candidates, java.util.Set.of(callerModule), keepPatterns,
                java.util.Map.of());
        pinnedOut.putAll(split.pinned());
        return VaubanLayerFactory.applicationPaths(configuration, List.of(), split.parentNames(),
                java.util.Set.of(callerModule));
    }

    private static boolean installLayer(List<Path> paths, ModuleLayer parentLayer, String origin,
            Installation found) {
        // Before anything starts the common pool: its workers then get the application's loader (BUG-20261118-93).
        CommonPoolThreadFactory.prepare();
        try {
            var parentLoader = Thread.currentThread().getContextClassLoader();
            var appLayer = VaubanLayerFactory.createAppLayer(paths, parentLayer,
                    parentLoader, pluginContext());
            PARENT_LOADER_BEFORE_INSTALL.set(parentLoader);
            Thread.currentThread().setContextClassLoader(appLayer.loader());
            INSTALLED.set(appLayer);
            INSTALLATION.set(found);
            CommonPoolThreadFactory.useLoader(appLayer.loader());
            if (!CommonPoolThreadFactory.installed()) {
                LOG.log(System.Logger.Level.WARNING, COMMON_POOL_WARNING);
            }
            LOG.log(System.Logger.Level.INFO, "Application layer ready: modules {0} ({1})",
                    appLayer.moduleNames(), origin);
            return true;
        } catch (IOException | java.lang.module.FindException | SecurityException e) {
            // A SecurityException: an encrypted jar whose key the start does not have.
            var failure = layerFailure(origin, e);
            LOG.log(System.Logger.Level.WARNING, failureLine(failure));
            throw failure;
        }
    }

    private static final String LAYER_FAILURE = "Cannot create the application layer";

    private static final java.util.regex.Pattern MISSING_MODULE =
            java.util.regex.Pattern.compile("Module (\\S+) not found");

    /**
     * The warning logged when the application layer cannot be created, worded as the one of a boot that fails in a
     * phase: the layer comes before the first phase, and a launch that waits for {@code startup failed} must see it.
     */
    static String failureLine(IllegalStateException failure) {
        return "Vidocq startup failed in application layer" + failure.getMessage().substring(LAYER_FAILURE.length());
    }

    /**
     * Why the application layer could not be created. A JDK module the application requires, missing from the boot
     * layer, cannot be defined in a child layer: the message names the {@code --add-modules} that fixes a launch
     * written by hand ({@code vidocq:run}, {@code vidocq:dev} and {@code vidocq:package} add it, vidocq#254).
     */
    static IllegalStateException layerFailure(String origin, Exception e) {
        String message = LAYER_FAILURE + " (" + origin + "): " + e.getMessage();
        var missing = MISSING_MODULE.matcher(String.valueOf(e.getMessage()));
        if (e instanceof java.lang.module.FindException && missing.find()
                && java.lang.module.ModuleFinder.ofSystem().find(missing.group(1)).isPresent()) {
            message += ". A JDK module can only be resolved in the boot layer: add --add-modules "
                    + missing.group(1) + " to the java command (vidocq:run, vidocq:dev and vidocq:package add it:"
                    + " after adding such a requires, restart vidocq:dev)";
        }
        return new IllegalStateException(message, e);
    }

    /** The class loader of the installed application layer; {@code null} without one. */
    static io.vidocq.jakartaee.vauban.classloader.VaubanClassLoader installedLoader() {
        var layer = INSTALLED.get();
        return layer == null ? null : layer.loader();
    }

    /** The application layer installed by this JVM, or {@code null}. */
    static ModuleLayer installedLayer() {
        var layer = INSTALLED.get();
        return layer == null ? null : layer.layer();
    }

    /** How the installed application layer was found, or {@code null} when there is none. */
    static Installation installation() {
        return INSTALLED.get() == null ? null : INSTALLATION.get();
    }

    /**
     * The application's module in the installed test layer of a {@code @VidocqTest}, made of the test output over the
     * main output; {@code null} when the installed layer, if any, is not a test layer.
     */
    static Module testModule() {
        var found = installation();
        return found != null && TEST_LAYER_ORIGIN.equals(found.origin()) ? TEST_MODULE.get() : null;
    }

    static boolean alreadyInLayer() {
        for (var l = Thread.currentThread().getContextClassLoader(); l != null; l = l.getParent()) {
            if (l instanceof io.vidocq.jakartaee.vauban.classloader.VaubanClassLoader) {
                return true;
            }
        }
        return false;
    }

    /**
     * Exports the class' package to the runtime module through the layer controller —
     * the JDK-launcher technique, needed before any reflective touch of an application
     * type (packages are fully encapsulated).
     */
    static void exportToRuntime(Class<?> layerClass) {
        var layer = INSTALLED.get();
        if (layer != null && layerClass.getModule().getLayer() == layer.layer()) {
            layer.controller().addExports(layerClass.getModule(),
                    layerClass.getPackageName(), VidocqAppLayer.class.getModule());
        }
    }

    /**
     * Opens the class' package to the runtime module, on top of {@link #exportToRuntime}. An
     * export is enough to reach a {@code public} member; a main that is not public — which
     * Java 25 accepts — additionally needs {@code setAccessible}, which a named module grants
     * only for an open package (vidocq#88).
     */
    static void openToRuntime(Class<?> layerClass) {
        var layer = INSTALLED.get();
        if (layer != null && layerClass.getModule().getLayer() == layer.layer()) {
            layer.controller().addOpens(layerClass.getModule(),
                    layerClass.getPackageName(), VidocqAppLayer.class.getModule());
        }
    }

    /** The Vidocq bricks: module-name prefixes kept in the boot layer on top of Vauban's own rules. */
    private static final List<String> RUNTIME_MODULE_PREFIXES = List.of(
            "java.", "jdk.", "jakarta.", "org.eclipse.",
            "io.vidocq.jakartaee.vauban", "io.vidocq.jakartaee.cassini", "io.vidocq.transport.chappe",
            "io.vidocq.jakartaee.champollion", "io.vidocq.microprofile.cyrano", "io.vidocq.microprofile.cervantes",
            "io.vidocq.microprofile.knock", "io.vidocq.microprofile.dirac", "io.vidocq.microprofile.heisenberg",
            "io.vidocq.microprofile.grimm", "io.vidocq.microprofile.ravel", "io.vidocq.microprofile.humboldt",
            "io.vidocq.jakartaee.mansart", "io.vidocq.jakartaee.noether",
            "io.vidocq.runtime.core", "io.vidocq.runtime.spi",
            "io.vidocq.runtime.extensions");

    /**
     * Invokes the {@value #APP_MAIN_PROPERTY} class' main method through the installed layer
     * loader, in any of the shapes the Java SE launcher accepts ({@link ApplicationMain}).
     * Returns {@code false} when no application main is configured.
     */
    static boolean runAppMainIfConfigured(String[] args) {
        var mainName = System.getProperty(APP_MAIN_PROPERTY, "").strip();
        if (mainName.isEmpty()) {
            return false;
        }
        try {
            var mainClass = Class.forName(mainName, false,
                    Thread.currentThread().getContextClassLoader());
            var main = ApplicationMain.of(mainClass);
            // The class named by the property is instantiated for an instance main, but the
            // method can be declared higher up, in another package of another module: both
            // sides have to be reachable (vidocq#88).
            for (var type : main.typesToOpen()) {
                exportToRuntime(type);
                openToRuntime(type);
            }
            main.invoke(args);
            return true;
        } catch (ReflectiveOperationException e) {
            var cause = e instanceof java.lang.reflect.InvocationTargetException ite
                    ? ite.getCause() : e;
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new IllegalStateException("Cannot run application main " + mainName, cause);
        }
    }

    /** The sjar key provider when vauban-sjar is present, otherwise an empty context. */
    static PluginContext pluginContext() {
        try {
            var providerClass = Class.forName("io.vidocq.jakartaee.vauban.sjar.SjarKeyProvider");
            return (PluginContext) providerClass.getDeclaredConstructor().newInstance();
        } catch (Exception _) {
            return PluginContext.empty();
        }
    }
}
