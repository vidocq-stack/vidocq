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
package io.vidocq.jakartaee.cassini.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An IDE compiles the changed sources only, over the output of the previous build (Eclipse, VS Code): the services
 * files must still list the providers of the resources it did not compile again (BUG-20261222-50).
 */
class IncrementalServicesTest {

    private static final String ADAPTERS = "META-INF/services/io.vidocq.jakartaee.cassini.spi.gen.ResourceAdapter";
    private static final String ROUTES = "META-INF/services/io.vidocq.jakartaee.cassini.spi.gen.RouteProvider";

    @TempDir
    Path dir;

    @Test
    void aBuildOfOneResourceKeepsTheOthers() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Path hello = resource("Hello", "/hello");
        Path greeting = resource("Greeting", "/greeting");
        compile(out, hello, greeting);

        compile(out, greeting);

        assertEquals(List.of("demo.Greeting$$CassiniAdapter", "demo.Hello$$CassiniAdapter"), sorted(out, ADAPTERS));
        assertEquals(List.of("demo.Greeting$$CassiniRoutes", "demo.Hello$$CassiniRoutes"), sorted(out, ROUTES));
    }

    @Test
    void aResourceWhoseClassesAreGoneLeavesTheFiles() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Path hello = resource("Hello", "/hello");
        Path greeting = resource("Greeting", "/greeting");
        compile(out, hello, greeting);
        // The IDE deletes a removed source's classes and the files a processor generated from it.
        try (Stream<Path> classes = Files.list(out.resolve("demo"))) {
            for (Path file : classes.filter(f -> f.getFileName().toString().startsWith("Hello")).toList()) {
                Files.delete(file);
            }
        }

        compile(out, greeting);

        assertEquals(List.of("demo.Greeting$$CassiniAdapter"), sorted(out, ADAPTERS));
        assertEquals(List.of("demo.Greeting$$CassiniRoutes"), sorted(out, ROUTES));
    }

    @Test
    void aClassThatLostItsPathLosesItsRoutes() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Path hello = resource("Hello", "/hello");
        Path greeting = resource("Greeting", "/greeting");
        compile(out, hello, greeting);
        Files.writeString(hello, "package demo;\npublic class Hello {\n    public String get() { return \"hi\"; }\n}\n");

        compile(out, hello, greeting);

        assertEquals(List.of("demo.Greeting$$CassiniRoutes"), sorted(out, ROUTES));
    }

    @Test
    void aFullBuildListsTheResourcesInCompilationOrder() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));

        compile(out, resource("Hello", "/hello"), resource("Greeting", "/greeting"));

        assertEquals("demo.Hello$$CassiniAdapter\ndemo.Greeting$$CassiniAdapter\n",
                Files.readString(out.resolve(ADAPTERS)));
    }

    private Path resource(String name, String path) throws IOException {
        Path file = dir.resolve("src/demo/" + name + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                package demo;
                @jakarta.ws.rs.Path("%s")
                public class %s {
                    @jakarta.ws.rs.GET
                    public String get() { return "hi"; }
                }
                """.formatted(path, name));
        return file;
    }

    private static List<String> sorted(Path out, String services) throws IOException {
        return Files.readAllLines(out.resolve(services)).stream().filter(l -> !l.isBlank()).sorted().toList();
    }

    /** Compiles {@code sources} into {@code out}, with {@code out} on the class path as an IDE does. */
    private static void compile(Path out, Path... sources) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, null)) {
            List<File> classPath = new ArrayList<>();
            classPath.add(out.toFile());
            for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator, -1)) {
                if (!entry.isBlank()) classPath.add(new File(entry));
            }
            ModuleLayer layer = IncrementalServicesTest.class.getModule().getLayer();
            if (layer != null) {
                layer.configuration().modules().forEach(module -> module.reference().location()
                        .filter(uri -> "file".equals(uri.getScheme())).ifPresent(uri -> classPath.add(new File(uri))));
            }
            files.setLocation(StandardLocation.CLASS_OUTPUT, List.of(out.toFile()));
            File generated = Files.createDirectories(out.resolveSibling("generated")).toFile();
            files.setLocation(StandardLocation.SOURCE_OUTPUT, List.of(generated));
            files.setLocation(StandardLocation.CLASS_PATH, classPath);
            var task = compiler.getTask(null, files, diagnostics, List.of("--release", "25", "-proc:full"), null,
                    files.getJavaFileObjects(sources));
            task.setProcessors(List.of(new CassiniResourceProcessor()));
            assertTrue(task.call(), () -> diagnostics.getDiagnostics().toString());
        }
    }
}
