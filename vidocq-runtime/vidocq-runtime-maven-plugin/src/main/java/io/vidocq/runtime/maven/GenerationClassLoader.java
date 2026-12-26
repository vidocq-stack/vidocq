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

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;

/**
 * The class loader of Vauban's generation in {@code vidocq:generate}: the project's classes and dependencies.
 *
 * <p>It reads its resources, the class files Vauban describes among them, from jar files of their own, which each
 * stream closes. {@code URLClassLoader} would read the JDK's cached jar file, one per jar for the whole JVM, and close
 * it when this loader closes: in a parallel build, under a read of the same jar by another module
 * (BUG-20261226-21).
 */
final class GenerationClassLoader extends URLClassLoader {

    GenerationClassLoader(List<URL> path, ClassLoader parent) {
        super(path.toArray(new URL[0]), parent);
    }

    /** The resource, as {@code getResource} finds it; {@code null} when it cannot be opened, as in the JDK. */
    @Override
    public InputStream getResourceAsStream(String name) {
        var url = getResource(name);
        if (url == null) {
            return null;
        }
        try {
            var connection = url.openConnection();
            connection.setUseCaches(false);
            return connection.getInputStream();
        } catch (IOException _) {
            return null;
        }
    }
}
