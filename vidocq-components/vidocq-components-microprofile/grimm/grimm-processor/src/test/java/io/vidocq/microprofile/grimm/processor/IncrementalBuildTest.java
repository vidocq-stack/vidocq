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
package io.vidocq.microprofile.grimm.processor;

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
 * An IDE compiles the changed sources only, over the output of the previous build (Eclipse, VS Code): the services file of the contributions and the list of the definitions must
 * still list the classes it did not compile again, and drop those that are gone (BUG-20261222-55).
 */
class IncrementalBuildTest {

    private static final String SERVICES = "META-INF/services/io.vidocq.microprofile.grimm.spi.gen.OpenApiContribution";

    @TempDir
    Path dir;

    @Test
    void aBuildOfOneClassKeepsTheOthers() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Path alpha = source("Alpha");
        Path beta = source("Beta");
        compile(out, alpha, beta);

        compile(out, beta);

        assertEquals(List.of("t.Alpha$$GrimmModel", "t.Beta$$GrimmModel"), lines(out, SERVICES));
    }

    @Test
    void aClassWhoseFilesAreGoneLeavesTheList() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Path alpha = source("Alpha");
        Path beta = source("Beta");
        compile(out, alpha, beta);
        deleteClassesOf(out, "Alpha");

        compile(out, beta);

        assertEquals(List.of("t.Beta$$GrimmModel"), lines(out, SERVICES));
    }

    @Test
    void aClassCompiledAgainDecidesOnItsEntry() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Path alpha = source("Alpha");
        Path beta = source("Beta");
        compile(out, alpha, beta);
        Files.writeString(alpha, "package t;\npublic class Alpha {}\n");

        compile(out, alpha, beta);

        assertEquals(List.of("t.Beta$$GrimmModel"), lines(out, SERVICES));
    }

    @Test
    void aBuildOfAResourceKeepsTheApplicationInTheDefinitions() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Path api = write("Api", """
                package t;
                @jakarta.ws.rs.ApplicationPath("/api")
                public class Api extends jakarta.ws.rs.core.Application {}
                """);
        Path beta = source("Beta");
        compile(out, api, beta);

        compile(out, beta);

        assertEquals(List.of("t.Api"), lines(out, io.vidocq.microprofile.grimm.spi.gen.OpenApiContribution.DEFINITIONS));
    }

    private Path source(String name) throws IOException {
        return write(name, """
                package t;
                @jakarta.ws.rs.Path("/%s")
                public class %<s {
                    @jakarta.ws.rs.GET
                    public String get() { return ""; }
                }
                """.formatted(name));
    }

    private Path write(String name, String content) throws IOException {
        Path file = dir.resolve("src/t/" + name + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }

    /** The IDE deletes a removed source's classes and the files a processor generated from it. */
    private static void deleteClassesOf(Path out, String name) throws IOException {
        try (Stream<Path> files = Files.list(out.resolve("t"))) {
            for (Path file : files.filter(f -> f.getFileName().toString().startsWith(name)).toList()) {
                Files.delete(file);
            }
        }
    }

    private static List<String> lines(Path out, String file) throws IOException {
        return Files.readAllLines(out.resolve(file)).stream().filter(l -> !l.isBlank()).toList();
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
            ModuleLayer layer = IncrementalBuildTest.class.getModule().getLayer();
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
            task.setProcessors(List.of(new GrimmModelProcessor()));
            assertTrue(task.call(), () -> diagnostics.getDiagnostics().toString());
        }
    }
}
