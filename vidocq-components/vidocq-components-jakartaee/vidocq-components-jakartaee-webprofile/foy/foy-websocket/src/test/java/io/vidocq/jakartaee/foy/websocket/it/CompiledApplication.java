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
package io.vidocq.jakartaee.foy.websocket.it;

import io.vidocq.jakartaee.foy.processor.FoyWebComponentProcessor;

import javax.annotation.processing.Processor;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The classes of an application, compiled for one test with Foy's processor or without it, each archive in its own
 * directory. Its loader is a child of the tests' one: the application may use {@link Events}.
 */
public final class CompiledApplication implements AutoCloseable {

    private final Path root;
    private final List<URL> archives = new ArrayList<>();
    private final List<File> classPath = new ArrayList<>();
    private URLClassLoader loader;

    public CompiledApplication(Path root) {
        this.root = root;
        for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator, -1)) {
            if (!entry.isBlank()) {
                classPath.add(new File(entry));
            }
        }
    }

    /** Compiles an archive with Foy's processor. */
    public CompiledApplication archive(Map<String, String> sources) throws IOException {
        return archive(sources, List.of(new FoyWebComponentProcessor()));
    }

    /** Compiles an archive as a build without Foy's processor does. */
    public CompiledApplication archiveWithoutProcessor(Map<String, String> sources) throws IOException {
        return archive(sources, List.of());
    }

    private CompiledApplication archive(Map<String, String> sources, List<Processor> processors) throws IOException {
        List<String> refusal = compile(sources, processors);
        assertTrue(refusal.isEmpty(), refusal::toString);
        return this;
    }

    /** The errors of an archive that does not compile with Foy's processor; empty for one that does. */
    public List<String> errors(Map<String, String> sources) throws IOException {
        return compile(sources, List.of(new FoyWebComponentProcessor()));
    }

    /** Compiles an archive, and gives the compile errors. */
    private List<String> compile(Map<String, String> sources, List<Processor> processors) throws IOException {
        Path archive = root.resolve("archive" + archives.size());
        Path classes = Files.createDirectories(archive.resolve("classes"));
        List<Path> files = new ArrayList<>();
        for (var source : sources.entrySet()) {
            Path file = archive.resolve("src").resolve(source.getKey().replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            files.add(Files.writeString(file, source.getValue()));
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, null)) {
            manager.setLocation(StandardLocation.CLASS_OUTPUT, List.of(classes.toFile()));
            manager.setLocation(StandardLocation.SOURCE_OUTPUT,
                    List.of(Files.createDirectories(archive.resolve("generated")).toFile()));
            manager.setLocation(StandardLocation.CLASS_PATH, classPath);
            var task = compiler.getTask(null, manager, diagnostics,
                    List.of(processors.isEmpty() ? "-proc:none" : "-proc:full"), null,
                    manager.getJavaFileObjectsFromPaths(files));
            if (!processors.isEmpty()) {
                task.setProcessors(processors);
            }
            if (!task.call()) {
                return diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                        .map(d -> d.getMessage(Locale.ROOT)).toList();
            }
        }
        archives.add(classes.toUri().toURL());
        classPath.add(classes.toFile());
        return List.of();
    }

    /** The archives compiled so far, in order. */
    List<URL> archives() {
        return List.copyOf(archives);
    }

    /** The loader of the archives compiled so far. */
    ClassLoader loader() {
        if (loader == null) {
            loader = new URLClassLoader(archives.toArray(URL[]::new), CompiledApplication.class.getClassLoader());
        }
        return loader;
    }

    public Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, true, loader());
    }

    @Override
    public void close() throws IOException {
        if (loader != null) {
            loader.close();
        }
    }
}
