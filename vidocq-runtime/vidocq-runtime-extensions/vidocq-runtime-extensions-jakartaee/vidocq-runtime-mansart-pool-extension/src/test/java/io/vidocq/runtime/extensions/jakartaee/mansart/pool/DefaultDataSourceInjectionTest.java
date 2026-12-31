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
package io.vidocq.runtime.extensions.jakartaee.mansart.pool;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A plain {@code @Inject DataSource} builds with the pool extension alone, on the module path and on the class path
 * (Vidocq/vidocq#1292).
 *
 * <p>The default pool is a bean the extension adds when the application starts, after the build has checked the
 * injections, so Vauban's processor found no bean of type {@code DataSource} and failed the build with
 * {@code Unsatisfied dependency}, while {@code Instance<DataSource>}, which the build does not check, worked. The
 * extension declares the bean with {@code @HostBeans} on its module declaration: an application on the module path
 * reads the declaration, and one on the class path finds the marker the extension's own compilation wrote. Nothing is
 * on the application's annotation processor path but Vauban's processor, as in an application that declares only the
 * extension.
 *
 * <p>Each case runs {@code javac} in a process of its own: in process, the class loader of the processor path has the
 * test's class path as its parent, and the extension would be on the processor path whatever the options say.
 */
class DefaultDataSourceInjectionTest {

    private static final String VAUBAN_PROCESSOR = "io.vidocq.jakartaee.vauban.processor.VaubanProcessor";
    private static final String POOL_MODULE = "io.vidocq.runtime.extensions.jakartaee.mansart.pool";

    /** Where the application finds the extension. */
    enum Layout { MODULE_PATH, CLASS_PATH }

    @TempDir
    Path tempDir;

    @ParameterizedTest
    @EnumSource(Layout.class)
    void aPlainInjectionOfTheDefaultPoolBuilds(Layout layout) throws Exception {
        var result = compile(layout, "@Inject DataSource pool;", "");

        assertTrue(result.success(), "a plain @Inject DataSource must build on " + layout + ": " + result.errors());
    }

    @ParameterizedTest
    @EnumSource(Layout.class)
    void aDataSourceTheApplicationProducesStillWins(Layout layout) throws Exception {
        var result = compile(layout, "@Inject DataSource pool;", """
                @Produces @jakarta.inject.Singleton DataSource own() { return null; }
                """);

        assertTrue(result.success(), "the host bean stands in for a bean nobody else has: " + result.errors());
    }

    @ParameterizedTest
    @EnumSource(Layout.class)
    void aNamedPoolNobodyServesStillFailsTheBuild(Layout layout) throws Exception {
        var result = compile(layout, "@Inject @Named(\"ghost\") DataSource ghost;", "");

        assertFalse(result.success(), "no @Named bean serves it: the main pool does not stand in for it");
        assertTrue(result.errors().stream().anyMatch(m -> m.contains("Unsatisfied dependency")), result.errors().toString());
    }

    @ParameterizedTest
    @EnumSource(Layout.class)
    void aTypeTheExtensionDoesNotAddStillFailsTheBuild(Layout layout) throws Exception {
        var result = compile(layout, "@Inject java.sql.Driver driver;", "");

        assertFalse(result.success(), "the extension adds a DataSource, nothing else");
        assertTrue(result.errors().stream().anyMatch(m -> m.contains("Unsatisfied dependency")), result.errors().toString());
    }

    private record Result(boolean success, List<String> errors) {
    }

    /** Compiles an application class with {@code fields} and {@code members}, with Vauban's processor, on {@code layout}. */
    private Result compile(Layout layout, String fields, String members) throws Exception {
        Path src = Files.createDirectories(tempDir.resolve("src/app"));
        var sources = new ArrayList<String>();
        if (layout == Layout.MODULE_PATH) {
            Path moduleInfo = Files.writeString(tempDir.resolve("src/module-info.java"), """
                    module repro.app {
                        requires %s;
                        requires java.sql;
                        requires jakarta.cdi;
                    }
                    """.formatted(POOL_MODULE));
            sources.add(moduleInfo.toString());
        }
        sources.add(Files.writeString(src.resolve("Report.java"), """
                package app;

                import jakarta.enterprise.context.ApplicationScoped;
                import jakarta.enterprise.inject.Produces;
                import jakarta.inject.Inject;
                import jakarta.inject.Named;
                import javax.sql.DataSource;

                @ApplicationScoped
                public class Report {
                    %s
                    %s
                }
                """.formatted(fields, members)).toString());
        Path classes = Files.createDirectories(tempDir.resolve("classes"));
        Path gen = Files.createDirectories(tempDir.resolve("gen"));
        String path = String.join(File.pathSeparator, entries(false));
        var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "javac").toString(), "--release", "25", "-proc:full",
                layout == Layout.MODULE_PATH ? "--module-path" : "-classpath", path,
                "-processorpath", String.join(File.pathSeparator, entries(true)),
                "-processor", VAUBAN_PROCESSOR, "-d", classes.toString(), "-s", gen.toString()));
        command.addAll(sources);
        Process javac = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(javac.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean ok = javac.waitFor() == 0;
        return new Result(ok, output.lines().filter(line -> line.contains("error:")).toList());
    }

    /**
     * The path entries of the test: the module path and the class path of the surefire run, and what the class loader
     * knows. For a processor path, without the extension: it is a dependency of the application, which the processor
     * does not read, and the very jar whose bean the build cannot see.
     */
    private List<String> entries(boolean processorPath) throws Exception {
        Set<String> entries = new LinkedHashSet<>();
        for (String property : List.of("jdk.module.path", "java.class.path")) {
            String value = System.getProperty(property);
            if (value != null && !value.isBlank()) {
                entries.addAll(List.of(value.split(File.pathSeparator)));
            }
        }
        for (ClassLoader cl = getClass().getClassLoader(); cl != null; cl = cl.getParent()) {
            if (cl instanceof URLClassLoader ucl) {
                for (URL url : ucl.getURLs()) {
                    entries.add(new File(url.toURI()).getAbsolutePath());
                }
            }
        }
        entries.add(Path.of(MansartPoolExtension.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString());
        var result = new ArrayList<String>();
        for (String entry : entries) {
            boolean extension = entry.contains("vidocq-runtime-mansart-pool-extension")
                    && !entry.contains("pool-extension-dev");
            if (!(processorPath && extension) && !entry.contains("test-classes")) {
                result.add(entry);
            }
        }
        return result;
    }
}
