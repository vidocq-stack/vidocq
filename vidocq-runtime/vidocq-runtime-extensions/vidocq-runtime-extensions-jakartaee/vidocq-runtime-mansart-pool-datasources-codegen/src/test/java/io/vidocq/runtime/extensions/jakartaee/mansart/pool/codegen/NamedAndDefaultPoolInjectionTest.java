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
package io.vidocq.runtime.extensions.jakartaee.mansart.pool.codegen;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The main pool and a named one, injected side by side, build with Vauban's processor and this bundle on the processor
 * path (Vidocq/vidocq#1292).
 *
 * <p>This bundle generates the {@code @Named} holder of {@code audit}; the pool extension, a dependency of the
 * application, declares the bean of the main pool, so a plain {@code @Inject DataSource} builds too, and the generated
 * holder is no candidate for it (it carries the {@code ManagedDataSource} qualifier). What a plain injection alone does
 * is {@code DefaultDataSourceInjectionTest}, in the pool extension.
 */
class NamedAndDefaultPoolInjectionTest {

    private static final String VAUBAN_PROCESSOR = "io.vidocq.jakartaee.vauban.processor.VaubanProcessor";

    @TempDir
    Path tempDir;

    @Test
    void aPlainInjectionAndANamedOneCompileTogether() throws Exception {
        Path source = write("app/Orders.java", """
                package app;
                import io.vidocq.runtime.extensions.jakartaee.mansart.pool.VidocqDataSources;
                import jakarta.enterprise.context.ApplicationScoped;
                import jakarta.inject.Inject;
                import jakarta.inject.Named;
                import javax.sql.DataSource;
                @VidocqDataSources("audit")
                @ApplicationScoped
                public class Orders {
                    @Inject DataSource pool;
                    @Inject @Named("audit") DataSource audit;
                }
                """);

        List<String> errors = new ArrayList<>();
        boolean ok = compile(List.of(source.toFile()), errors);

        assertTrue(ok, "the main pool and a named one must not make each other ambiguous: " + errors);
    }

    private Path write(String relative, String text) throws Exception {
        Path file = tempDir.resolve("src").resolve(relative);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    /**
     * Runs {@code javac} in a process of its own. In process, the class loader of the processor path has the test's
     * class path as its parent, so the pool extension would be on the processor path whatever the options say.
     */
    private boolean compile(List<File> sources, List<String> messages) throws Exception {
        Path classes = Files.createDirectories(tempDir.resolve("classes"));
        Path gen = Files.createDirectories(tempDir.resolve("gen"));
        String cp = effectiveClasspath();
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "javac").toString(),
                "-classpath", cp,
                "-processorpath", processorPath(cp),
                "-processor", VAUBAN_PROCESSOR + "," + VidocqDataSourcesProcessor.class.getName(),
                "-d", classes.toString(),
                "-s", gen.toString()));
        sources.forEach(source -> command.add(source.getPath()));
        Process javac = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(javac.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean ok = javac.waitFor() == 0;
        output.lines().filter(line -> line.contains("error:")).forEach(messages::add);
        return ok;
    }

    /**
     * What an application's annotation processor path holds: the bundles, not the pool extension. The extension is a
     * dependency of the application, which the processor does not read, and the very jar whose bean the build cannot see.
     */
    private static String processorPath(String classpath) {
        return String.join(File.pathSeparator, List.of(classpath.split(File.pathSeparator)).stream()
                .filter(entry -> !entry.contains("vidocq-runtime-mansart-pool-extension"))
                .toList());
    }

    /** java.class.path plus any URLClassLoader URLs, to work under classpath or module-path Surefire. */
    private String effectiveClasspath() {
        Set<String> entries = new LinkedHashSet<>();
        String jcp = System.getProperty("java.class.path");
        if (jcp != null && !jcp.isBlank()) {
            entries.addAll(List.of(jcp.split(File.pathSeparator)));
        }
        for (ClassLoader cl = getClass().getClassLoader(); cl != null; cl = cl.getParent()) {
            if (cl instanceof URLClassLoader ucl) {
                for (URL u : ucl.getURLs()) {
                    try {
                        entries.add(new File(u.toURI()).getAbsolutePath());
                    } catch (Exception _) {
                        // non-file URL: skip
                    }
                }
            }
        }
        return String.join(File.pathSeparator, new ArrayList<>(entries));
    }
}
