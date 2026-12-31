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
package io.vidocq.microprofile.ravel.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An IDE compiles the changed sources only, over the output of the previous build (Eclipse, VS Code): the factories
 * services file and the converters class must still hold the classes it did not compile again (BUG-20261222-57).
 */
class IncrementalBuildTest {

    private static final String FACTORIES = "META-INF/services/io.vidocq.microprofile.ravel.spi.GeneratedConfigProperties";

    @TempDir
    Path dir;

    @Test
    void aBuildOfOneClassKeepsTheFactoriesOfTheOthers() throws IOException {
        Path alpha = properties("Alpha");
        Path beta = properties("Beta");
        compile(alpha, beta);

        compile(beta);

        assertEquals(List.of("t.Alpha$$RavelConfigProperties", "t.Beta$$RavelConfigProperties"), sorted(FACTORIES));
    }

    @Test
    void aClassWhoseFilesAreGoneLeavesTheFactories() throws IOException {
        Path alpha = properties("Alpha");
        Path beta = properties("Beta");
        compile(alpha, beta);
        try (Stream<Path> files = Files.list(dir.resolve("out/t"))) {
            for (Path file : files.filter(f -> f.getFileName().toString().startsWith("Alpha")).toList()) {
                Files.delete(file);
            }
        }

        compile(beta);

        assertEquals(List.of("t.Beta$$RavelConfigProperties"), sorted(FACTORIES));
    }

    @Test
    void aBuildOfOneClassKeepsTheConvertersOfTheOthers() throws IOException {
        Path timeouts = write("Timeouts", "@ConfigProperty(name = \"timeout\") java.time.Duration timeout;");
        Path links = write("Links", "@ConfigProperty(name = \"home\") java.net.URI home;");
        compile(timeouts, links);

        compile(links);

        String converters = Files.readString(dir.resolve("generated/t/_RavelConverters.java"));
        assertTrue(converters.contains("case \"java.time.Duration\"") && converters.contains("case \"java.net.URI\""),
                converters);
        assertEquals(List.of("t._RavelConverters"),
                sorted("META-INF/services/io.vidocq.microprofile.ravel.spi.GeneratedConverters"));
    }

    private Path properties(String name) throws IOException {
        Path file = dir.resolve("src/t/" + name + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                package t;
                @org.eclipse.microprofile.config.inject.ConfigProperties(prefix = "%s")
                public class %<s {
                    public String greeting = "hi";
                }
                """.formatted(name));
        return file;
    }

    private Path write(String name, String field) throws IOException {
        Path file = dir.resolve("src/t/" + name + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                package t;
                import org.eclipse.microprofile.config.inject.ConfigProperty;
                public class %s {
                    %s
                }
                """.formatted(name, field));
        return file;
    }

    private List<String> sorted(String file) throws IOException {
        return Files.readAllLines(dir.resolve("out").resolve(file)).stream().filter(l -> !l.isBlank()).sorted().toList();
    }

    /** Compiles {@code sources} into {@code dir/out}, with that output on the class path as an IDE does. */
    private void compile(Path... sources) throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Path generated = Files.createDirectories(dir.resolve("generated"));
        var path = new ArrayList<String>();
        path.add(out.toString());
        path.add(System.getProperty("java.class.path"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var task = compiler.getTask(null, files, diagnostics,
                    List.of("-d", out.toString(), "-s", generated.toString(), "-proc:full",
                            "-classpath", String.join(File.pathSeparator, path)),
                    null, files.getJavaFileObjectsFromPaths(List.of(sources)));
            task.setProcessors(List.of(new RavelProcessor()));
            assertTrue(task.call(), () -> "compilation failed: " + diagnostics.getDiagnostics());
        }
    }
}
