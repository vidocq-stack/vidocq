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

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * The parent loader of a test layer: the loader of the test JVM, without the resources of the outputs the layer merged.
 *
 * <p>The test JVM has the test and main outputs on its class path (or its module path), and a Vauban loader lists the
 * resources of its parent before its own: every resource of the outputs was listed twice, the original and its copy in
 * the merge, two different URLs. Noether counted the {@code META-INF/persistence.xml} of an application as two
 * declarations of its unit, and every {@code @VidocqTest} class failed at start (BUG-20261223-01). The merge holds every
 * file of the outputs, so hiding them here leaves each one listed once, as the merge orders them: the test output's
 * copy over the main output's. Classes still load from the parent as they are: those of the application's module come
 * from the layer, which defines its packages.
 */
final class TestLayerParentLoader extends ClassLoader {

    static {
        registerAsParallelCapable();
    }

    private final List<Path> hidden;

    /**
     * @param parent the loader of the test JVM
     * @param roots  the outputs merged into the layer, whose resources {@code parent} no longer gives
     */
    TestLayerParentLoader(ClassLoader parent, List<Path> roots) {
        super("vidocq-test-layer-parent", parent);
        this.hidden = roots.stream().map(root -> root.toAbsolutePath().normalize()).toList();
    }

    @Override
    public URL getResource(String name) {
        var url = super.getResource(name);
        if (url == null || !inMergedOutput(url)) {
            return url;
        }
        try {
            var others = getResources(name);
            return others.hasMoreElements() ? others.nextElement() : null;
        } catch (IOException _) {
            return null;
        }
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        var urls = Collections.list(super.getResources(name));
        urls.removeIf(this::inMergedOutput);
        return Collections.enumeration(urls);
    }

    /** Whether {@code url} is a file of one of the merged outputs. */
    private boolean inMergedOutput(URL url) {
        if (!"file".equals(url.getProtocol())) {
            return false;
        }
        try {
            var file = Path.of(url.toURI()).toAbsolutePath().normalize();
            return hidden.stream().anyMatch(file::startsWith);
        } catch (URISyntaxException | IllegalArgumentException _) {
            return false;
        }
    }
}
