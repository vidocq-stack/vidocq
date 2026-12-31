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
package io.vidocq.jakartaee.foy.tck.arquillian;

import org.jboss.shrinkwrap.api.exporter.ExplodedExporter;
import org.jboss.shrinkwrap.api.spec.WebArchive;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.stream.Stream;

/**
 * The class loader of one deployed war: its {@code WEB-INF/classes}, then its {@code WEB-INF/lib} jars, before the test
 * class loader (Servlet 6.1 section 10.7.2). The client of a test and the application it calls then share no static
 * state, and a service file of a lib jar belongs to the application alone.
 */
final class WarClassLoader extends URLClassLoader {

    static {
        registerAsParallelCapable();
    }

    private final Path root;

    private WarClassLoader(Path root, URL[] urls, ClassLoader parent) {
        super(urls, parent);
        this.root = root;
    }

    /** Writes {@code war} into a temporary directory, which {@link #close} deletes. */
    static WarClassLoader of(WebArchive war, ClassLoader parent) throws IOException {
        Path root = Files.createTempDirectory("foy-tck-war-");
        Path webInf = war.as(ExplodedExporter.class).exportExploded(root.toFile()).toPath().resolve("WEB-INF");
        List<URL> urls = new ArrayList<>();
        Path classes = webInf.resolve("classes");
        if (Files.isDirectory(classes)) {
            urls.add(classes.toUri().toURL());
        }
        File[] jars = webInf.resolve("lib").toFile().listFiles((_, name) -> name.endsWith(".jar"));
        if (jars != null) {
            Arrays.sort(jars);
            for (File jar : jars) {
                urls.add(jar.toURI().toURL());
            }
        }
        return new WarClassLoader(root, urls.toArray(URL[]::new), parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> type = findLoadedClass(name);
            if (type == null) {
                type = name.startsWith("java.") || name.startsWith("jakarta.") ? null : ownClass(name);
            }
            return type != null ? type : super.loadClass(name, resolve);
        }
    }

    private Class<?> ownClass(String name) {
        try {
            return findClass(name);
        } catch (ClassNotFoundException _) {
            return null;
        }
    }

    @Override
    public URL getResource(String name) {
        URL own = findResource(name);
        return own != null ? own : super.getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        List<URL> all = Collections.list(findResources(name));
        all.addAll(Collections.list(getParent().getResources(name)));
        return Collections.enumeration(all);
    }

    @Override
    public void close() throws IOException {
        super.close();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }
}
