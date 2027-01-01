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

import io.vidocq.jakartaee.vauban.classloader.VaubanLayerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.lang.module.ModuleFinder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The application layer of an in-process test: the application's module made of its test output over its main output,
 * as {@code --patch-module} orders them, resolved by Vauban into a layer of its own, with the libraries of the
 * application path next to it.
 *
 * <p>Internal: for vidocq-runtime-junit; no compatibility promise. It is public only because that module runs from
 * the class path of an application's tests.
 *
 * <p>Several layers may exist at once, one per test configuration; {@link #openTo(Module)} gives a test library the
 * reads and opens it needs on the application's module, test packages included.
 */
public final class TestApplicationLayer implements Closeable {

    private final VaubanLayerFactory.AppLayer layer;
    private final Module module;
    private final List<Path> roots;
    private volatile boolean closed;

    private TestApplicationLayer(VaubanLayerFactory.AppLayer layer, Module module, List<Path> roots) {
        this.layer = layer;
        this.module = module;
        this.roots = List.copyOf(roots);
    }

    /**
     * Merges {@code roots} into {@code mergedDirectory}, the first root winning on the same path, and resolves it with
     * {@code libraries} into a new Vauban layer, whose parent loader is the context class loader of before any test
     * layer was activated, without the resources of {@code roots}: the merge alone gives them. Installs nothing.
     *
     * @param roots           the outputs of the application's module, the test output first; a missing one is skipped
     * @param mergedDirectory the directory that keeps the merges between runs, one per content
     * @param libraries       the other archives of the application path
     * @throws IOException when the roots hold no module ({@code No Java module found on the application path}), or a
     *                     file cannot be copied
     */
    public static TestApplicationLayer create(List<Path> roots, Path mergedDirectory, List<Path> libraries)
            throws IOException {
        var merged = TestLayerDirectory.merge(roots, mergedDirectory);
        var paths = new ArrayList<Path>();
        paths.add(merged);
        paths.addAll(libraries);
        var parentLayer = TestApplicationLayer.class.getModule().getLayer();
        if (parentLayer == null) {
            // class-path launch — the runtime lives in the unnamed module
            parentLayer = ModuleLayer.boot();
        }
        // the test JVM has the roots on its path too: their resources come from the merge alone (BUG-20261223-01)
        var parentLoader = new TestLayerParentLoader(VidocqAppLayer.parentLoaderForTest(), roots);
        var appLayer = VaubanLayerFactory.createAppLayer(paths, parentLayer, parentLoader,
                VidocqAppLayer.pluginContext());
        var name = ModuleFinder.of(merged).findAll().stream()
                .map(reference -> reference.descriptor().name())
                .findFirst()
                .orElseThrow(() -> new IOException("No Java module found in the test layer directory "
                        + merged));
        return new TestApplicationLayer(appLayer, appLayer.layer().findModule(name).orElseThrow(), roots);
    }

    /** The class loader of the layer. */
    public ClassLoader loader() {
        return layer.loader();
    }

    /** The layer. */
    public ModuleLayer layer() {
        return layer.layer();
    }

    /** The application's module, test packages included. */
    public Module module() {
        return module;
    }

    /** Makes the application's module read {@code other} and open every one of its packages to it. */
    public void openTo(Module other) {
        layer.controller().addReads(module, other);
        for (var pkg : module.getPackages()) {
            layer.controller().addOpens(module, pkg, other);
        }
    }

    /**
     * Makes this layer the one the runtime boots on: the installed application layer, under the origin
     * {@code test layer}, and the context class loader of the calling thread. It replaces the test layer active before.
     *
     * @throws IllegalStateException when the layer is closed, or a layer that is not a test layer is installed (an
     *                               application started by its own main in the same JVM)
     */
    public void activate() {
        if (closed) {
            throw new IllegalStateException("The test application layer of " + module.getName() + " is closed");
        }
        VidocqAppLayer.installTest(layer, module, roots);
    }

    /**
     * When this layer is the active one, uninstalls it and restores the context class loader of before the first
     * {@link #activate()}; otherwise does nothing.
     */
    public void deactivate() {
        VidocqAppLayer.uninstallTest(layer);
    }

    /** Deactivates the layer when it is the active one and closes its loader: the instance is unusable afterwards. */
    @Override
    public void close() throws IOException {
        closed = true;
        deactivate();
        layer.loader().close();
    }
}
