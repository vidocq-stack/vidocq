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
package io.vidocq.runtime.junit;

import io.vidocq.runtime.core.TestApplicationLayer;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringTokenizer;

/**
 * The context class loader of a test session: JUnit loads the test classes through it. While JUnit discovers them, a
 * {@code @VidocqTest} class comes from the application layer of its configuration, created the first time a class of
 * that configuration is asked for; every other class loads from the parent, as without it.
 *
 * <p>Outside a discovery, every class loads from the parent. A {@code @VidocqTest} class runs with its layer as the
 * context class loader, not this one; what still asks this one is a test without the annotation, and the application
 * it boots itself loads its bean list through it: the copies it gets are those of the class path, the test's own, not
 * a second copy of the application from a layer (BUG-20261223-42).</p>
 */
final class TestLayerFacade extends ClassLoader {

    static {
        registerAsParallelCapable();
    }

    /** Where the merges of a test output go: next to it, under the build directory. */
    static final String MERGES = "vidocq-test-layer";

    private static final List<String> NEVER_IN_A_LAYER = List.of("java.", "javax.", "jdk.", "sun.", "com.sun.",
            "org.junit.", "org.opentest4j.", "org.apiguardian.", "io.vidocq.runtime.junit.");

    private final Map<TestConfiguration, TestApplicationLayer> layers = new LinkedHashMap<>();
    private final Map<TestConfiguration, RuntimeException> failures = new LinkedHashMap<>();
    private final IdentityHashMap<ClassLoader, TestConfiguration> configurations = new IdentityHashMap<>();
    private final Map<TestConfiguration, Path> directories = new LinkedHashMap<>();

    /** The discoveries running: JUnit's, and those of a launcher a test runs itself. */
    private int discoveries;

    TestLayerFacade(ClassLoader parent) {
        super("vidocq-test-facade", parent);
    }

    /** A launcher starts discovering test classes: until it finishes, a {@code @VidocqTest} class comes from a layer. */
    synchronized void discoveryStarted() {
        discoveries++;
    }

    /** A launcher finished discovering, even when its discovery failed. */
    synchronized void discoveryFinished() {
        discoveries--;
    }

    private synchronized boolean discovering() {
        return discoveries > 0;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (!neverInALayer(name) && discovering()) {
            Optional<TestConfiguration> configuration = TestConfiguration.of(name, getParent());
            if (configuration.isPresent()) {
                TestApplicationLayer layer = layer(configuration.get(), name);
                if (layer != null) {
                    return layer.loader().loadClass(name);
                }
                // the extension reports why the layer could not be created
            }
        }
        return super.loadClass(name, resolve);
    }

    /** Whether {@code className} is in a package that is never loaded from an application layer. */
    static boolean neverInALayer(String className) {
        return NEVER_IN_A_LAYER.stream().anyMatch(className::startsWith);
    }

    /** The layer of {@code configuration}, created for {@code className}; {@code null} when that failed. */
    synchronized TestApplicationLayer layer(TestConfiguration configuration, String className) {
        TestApplicationLayer layer = layers.get(configuration);
        if (layer != null || failures.containsKey(configuration)) {
            return layer;
        }
        try {
            Path testRoot = root(className);
            layer = create(testRoot);
            directories.put(configuration, testRoot.getParent().resolve(MERGES));
        } catch (IOException | RuntimeException e) {
            failures.put(configuration, e instanceof RuntimeException runtime ? runtime
                    : new IllegalStateException(e.getMessage(), e));
            return null;
        }
        layers.put(configuration, layer);
        configurations.put(layer.loader(), configuration);
        return layer;
    }

    private TestApplicationLayer create(Path testRoot) throws IOException {
        List<Path> roots = new ArrayList<>();
        roots.add(testRoot);
        mainRoot(testRoot).ifPresent(roots::add);
        Thread thread = Thread.currentThread();
        ClassLoader context = thread.getContextClassLoader();
        // a new layer's parent is the context class loader: the parent of this one, never this one or a layer
        thread.setContextClassLoader(getParent());
        TestApplicationLayer layer;
        try {
            layer = TestApplicationLayer.create(roots, testRoot.getParent().resolve(MERGES), List.of());
        } finally {
            thread.setContextClassLoader(context);
        }
        for (Module module : testLibraries()) {
            layer.openTo(module);
        }
        return layer;
    }

    /**
     * The directory, under the build directory of the module, that holds the merges of the layer of
     * {@code configuration}, and the files of its application; {@code null} before the layer exists.
     */
    synchronized Path directoryOf(TestConfiguration configuration) {
        return directories.get(configuration);
    }

    /** The directory the class file of {@code className} is in, as the parent sees it. */
    private Path root(String className) throws IOException {
        String resource = className.replace('.', '/') + ".class";
        URL url = getParent().getResource(resource);
        if (url == null || !"file".equals(url.getProtocol())) {
            throw new IOException(className + " is not in a directory of compiled classes (" + url + "): "
                    + "@VidocqTest starts the application from the build output of its module.");
        }
        Path root;
        try {
            root = Path.of(url.toURI());
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new IOException("Cannot read the location of " + className + ": " + url, e);
        }
        for (int segments = resource.split("/").length; segments > 0; segments--) {
            root = root.getParent();
        }
        return root;
    }

    /**
     * The main output of the module: {@code classes} next to {@code test-classes} (Maven), {@code out/production/<m>}
     * next to {@code out/test/<m>} (IntelliJ IDEA), else the one directory of the module path that holds a module
     * descriptor. Several of them are not told apart: none is taken, rather than a sibling module's.
     */
    static Optional<Path> mainRoot(Path testRoot) {
        Path name = testRoot.getFileName();
        if (name != null && "test-classes".equals(name.toString())) {
            Path classes = testRoot.resolveSibling("classes");
            if (Files.isDirectory(classes)) {
                return Optional.of(classes);
            }
        }
        Path out = testRoot.getParent();
        if (name != null && out != null && out.getFileName() != null && "test".equals(out.getFileName().toString())
                && out.getParent() != null) {
            Path production = out.getParent().resolve("production").resolve(name);
            if (Files.isDirectory(production)) {
                return Optional.of(production);
            }
        }
        List<Path> candidates = new ArrayList<>();
        String modulePath = System.getProperty("jdk.module.path", "");
        StringTokenizer entries = new StringTokenizer(modulePath, File.pathSeparator);
        while (entries.hasMoreTokens()) {
            String entry = entries.nextToken();
            if (entry.isBlank()) {
                continue;
            }
            Path candidate = Path.of(entry);
            if (!candidate.equals(testRoot) && Files.isRegularFile(candidate.resolve("module-info.class"))) {
                candidates.add(candidate);
            }
        }
        return candidates.size() == 1 ? Optional.of(candidates.getFirst()) : Optional.empty();
    }

    /** The modules the application's module reads and opens its packages to: JUnit, the test libraries, this one. */
    private Set<Module> testLibraries() {
        Set<Module> modules = new LinkedHashSet<>();
        modules.add(getParent().getUnnamedModule());
        modules.add(TestLayerFacade.class.getModule());
        modules.add(org.junit.jupiter.api.Test.class.getModule());
        modules.add(org.junit.platform.commons.support.ReflectionSupport.class.getModule());
        return modules;
    }

    /** The configuration of the layer {@code loader} belongs to. */
    synchronized Optional<TestConfiguration> configurationOf(ClassLoader loader) {
        return Optional.ofNullable(configurations.get(loader));
    }

    /** The layer of {@code configuration}, once created. */
    synchronized Optional<TestApplicationLayer> layerOf(TestConfiguration configuration) {
        return Optional.ofNullable(layers.get(configuration));
    }

    /** Why the layer of {@code configuration} could not be created, if it could not. */
    synchronized Optional<RuntimeException> failureOf(TestConfiguration configuration) {
        return Optional.ofNullable(failures.get(configuration));
    }

    /** Closes every layer: a session over another class loader replaces this façade. */
    synchronized void close() {
        for (TestApplicationLayer layer : layers.values()) {
            try {
                layer.close();
            } catch (IOException _) {
                // the loader of a finished session: nothing reads it any more
            }
        }
        layers.clear();
        configurations.clear();
        failures.clear();
    }
}
