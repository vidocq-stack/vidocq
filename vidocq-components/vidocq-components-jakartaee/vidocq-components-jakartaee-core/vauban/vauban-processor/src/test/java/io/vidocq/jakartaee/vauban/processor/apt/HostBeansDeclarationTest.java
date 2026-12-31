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
package io.vidocq.jakartaee.vauban.processor.apt;

import io.vidocq.jakartaee.vauban.api.HostBeans;
import io.vidocq.jakartaee.vauban.api.VaubanComponentProvider;
import io.vidocq.jakartaee.vauban.processor.VaubanProcessor;
import jakarta.enterprise.context.ApplicationScoped;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A bean a module adds when the application starts, and declares with {@code @HostBeans} on its module declaration,
 * satisfies a plain injection point at build.
 *
 * <p>The pool extension of a runtime adds the holder of its connection pool at start, once the build has checked the
 * injections of the application. With nothing in sight that has the bean type {@code DataSource}, the processor
 * refused the build on {@code @Inject DataSource}, and only {@code Instance<DataSource>}, which a build does not
 * check, worked. The fixtures here are a module that adds such a bean, and an application that injects its type.
 */
@DisplayName("Host beans — a bean added at start, declared on its module, satisfies the injection point at build")
class HostBeansDeclarationTest {

    @TempDir
    Path tempDir;

    /** An extension module: it declares the type of the bean it adds at start, and has no class that is one. */
    private static Map<String, String> extension(String declaration) {
        return Map.of("module-info.java", """
                %s
                module repro.host {
                    requires io.vidocq.jakartaee.vauban.api;
                    requires java.sql;
                }
                """.formatted(declaration));
    }

    private static Map<String, String> app(String requires, String injected) {
        return Map.of(
                "module-info.java", """
                        module repro.app {
                            %s
                            requires java.sql;
                            requires io.vidocq.jakartaee.vauban.api;
                            requires jakarta.cdi;
                            provides io.vidocq.jakartaee.vauban.api.VaubanComponentProvider with io.repro.app._VaubanComponents;
                        }
                        """.formatted(requires),
                "io/repro/app/Report.java", """
                        package io.repro.app;

                        import jakarta.enterprise.context.ApplicationScoped;
                        import jakarta.enterprise.inject.Produces;
                        import jakarta.inject.Inject;
                        import jakarta.inject.Named;
                        import javax.sql.DataSource;

                        @ApplicationScoped
                        public class Report {
                            @Inject
                            %s injected;

                            public String text() { return String.valueOf(injected); }
                        }
                        """.formatted(injected));
    }

    @Test
    @DisplayName("a plain @Inject of the declared type compiles when the application requires the module")
    void aDeclaredHostBeanSatisfiesAPlainInjection() throws Exception {
        Path host = compileModule("host", extension(DECLARED));

        var result = compile("app", app("requires repro.host;", "DataSource"), host);

        assertTrue(result.success(), "the module declares the bean: " + result.messages());
    }

    @Test
    @DisplayName("the module may be required by another module of the graph")
    void aModuleRequiredThroughAnotherOneIsRead() throws Exception {
        Path host = compileModule("host", extension(DECLARED));
        Path middle = compileModule("middle", Map.of("module-info.java", """
                module repro.middle {
                    requires transitive repro.host;
                }
                """), host);

        var result = compile("app", app("requires repro.middle;", "DataSource"), host, middle);

        assertTrue(result.success(), "the graph holds the module: " + result.messages());
    }

    private static final String DECLARED = "@io.vidocq.jakartaee.vauban.api.HostBeans(javax.sql.DataSource.class)";

    static Stream<Arguments> unsatisfied() {
        return Stream.of(
                Arguments.of("a type the module does not declare", DECLARED, "requires repro.host;",
                        "java.sql.Driver"),
                Arguments.of("a qualified point: the host bean carries no @Named", DECLARED, "requires repro.host;",
                        "@Named(\"audit\") DataSource"),
                Arguments.of("a module the application does not read", DECLARED, "", "DataSource"),
                Arguments.of("a module that declares nothing", "", "requires repro.host;", "DataSource"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unsatisfied")
    @DisplayName("what the module does not declare is still an error")
    void whatIsNotDeclaredIsStillAnError(String ignored, String declaration, String requires, String injected)
            throws Exception {
        Path host = compileModule("host", extension(declaration));

        var result = compile("app", app(requires, injected), host);

        assertFalse(result.success(), "nobody adds it for the build: " + result.messages());
        assertTrue(result.messages().toString().contains("Unsatisfied dependency"), result.messages().toString());
    }

    @Test
    @DisplayName("a bean of the application with that type, @Default, is checked as before: no ambiguity")
    void theApplicationsOwnBeanIsNotMadeAmbiguous() throws Exception {
        Path host = compileModule("host", extension(DECLARED));
        var sources = new java.util.HashMap<>(app("requires repro.host;", "DataSource"));
        sources.put("io/repro/app/Own.java", """
                package io.repro.app;

                import jakarta.enterprise.context.ApplicationScoped;
                import jakarta.enterprise.inject.Produces;
                import javax.sql.DataSource;

                @ApplicationScoped
                public class Own {
                    @Produces
                    @jakarta.inject.Singleton
                    DataSource own() { return null; }
                }
                """);

        var result = compile("app", sources, host);

        assertTrue(result.success(), "the host bean only stands in for a bean nobody else has: " + result.messages());
    }

    private static Map<String, String> classPathApp(String injected) {
        return Map.of("io/repro/app/Report.java", """
                package io.repro.app;

                import jakarta.enterprise.context.ApplicationScoped;
                import jakarta.enterprise.inject.Instance;
                import jakarta.inject.Inject;
                import jakarta.inject.Named;
                import javax.sql.DataSource;

                @ApplicationScoped
                public class Report {
                    @Inject
                    %s injected;
                }
                """.formatted(injected));
    }

    @Test
    @DisplayName("a plain @Inject compiles when the extension's jar is on the class path")
    void aClassPathApplicationInjectsPlainly() throws Exception {
        Path host = compileModule("host", extension(DECLARED));

        var result = compileOnClassPath("app", classPathApp("DataSource"), host);

        assertTrue(result.success(), "the jar carries the declaration of the bean: " + result.messages());
    }

    @Test
    @DisplayName("on the class path too, a type nobody declares and a qualified point are errors")
    void aClassPathApplicationStillFailsWhatIsNotDeclared() throws Exception {
        Path host = compileModule("host", extension(DECLARED));
        Path none = compileModule("none", extension(""));

        var driver = compileOnClassPath("driver", classPathApp("java.sql.Driver"), host);
        var qualified = compileOnClassPath("qualified", classPathApp("@Named(\"audit\") DataSource"), host);
        var undeclared = compileOnClassPath("undeclared", classPathApp("DataSource"), none);

        assertFalse(driver.success(), driver.messages().toString());
        assertFalse(qualified.success(), qualified.messages().toString());
        assertFalse(undeclared.success(), undeclared.messages().toString());
    }

    @Test
    @DisplayName("an extension with no module declaration writes the annotation on a class")
    void aClassCarriesTheDeclarationWhenThereIsNoModule() throws Exception {
        var extension = Map.of("io/repro/host/PoolExtension.java", """
                package io.repro.host;

                @io.vidocq.jakartaee.vauban.api.HostBeans(javax.sql.DataSource.class)
                public class PoolExtension {
                }
                """);
        var host = compileOnClassPath("host", extension);
        assertTrue(host.success(), "the extension compiles: " + host.messages());

        var result = compileOnClassPath("app", classPathApp("DataSource"), host.classes());

        assertTrue(result.success(), "the marker is written for a class too: " + result.messages());
    }

    @Test
    @DisplayName("the declaration is a class of a package the type names, which no two modules share")
    void theDeclarationIsAMarkerOfItsOwnPackage() throws Exception {
        Path host = compileModule("host", extension("@io.vidocq.jakartaee.vauban.api.HostBeans({javax.sql.DataSource.class,"
                + " java.time.Clock.class})"));

        assertTrue(Files.isRegularFile(host.resolve("io/vidocq/jakartaee/vauban/hostbeans/javax/sql/DataSource.class")),
                "a marker for DataSource, in a package of its own");
        assertTrue(Files.isRegularFile(host.resolve("io/vidocq/jakartaee/vauban/hostbeans/java/time/Clock.class")),
                "a marker for Clock: a package of the Java platform has the marker prefix in front of it");
    }

    @Test
    @DisplayName("a member type is declared on the module path only, and the build says so")
    void aMemberTypeHasNoMarker() throws Exception {
        var host = compile("host", extension("@io.vidocq.jakartaee.vauban.api.HostBeans(java.util.Map.Entry.class)"));

        assertTrue(host.success(), host.messages().toString());
        assertTrue(host.messages().stream().anyMatch(m -> m.startsWith("WARNING") && m.contains("java.util.Map$Entry")
                && m.contains("no marker")), host.messages().toString());
        assertFalse(Files.exists(host.classes().resolve("io/vidocq/jakartaee/vauban/hostbeans")), "no marker written");
    }

    @Test
    @DisplayName("a type listed twice writes its marker once")
    void aTypeListedTwiceHasOneMarker() throws Exception {
        var sources = new java.util.HashMap<>(extension(DECLARED));
        sources.put("io/repro/host/PoolExtension.java", """
                package io.repro.host;

                @io.vidocq.jakartaee.vauban.api.HostBeans(javax.sql.DataSource.class)
                public class PoolExtension {
                }
                """);

        var host = compile("host", sources);

        assertTrue(host.success(), "one marker for the module and the class: " + host.messages());
        assertTrue(Files.isRegularFile(host.classes().resolve("io/vidocq/jakartaee/vauban/hostbeans/javax/sql/DataSource.class")));
    }

    @Test
    @DisplayName("a module that declares nothing carries no marker")
    void aModuleWithoutADeclarationCarriesNoMarker() throws Exception {
        Path none = compileModule("none", extension(""));

        assertFalse(Files.exists(none.resolve("io/vidocq/jakartaee/vauban/hostbeans")), "nothing generated");
    }

    // ---- Helpers -------------------------------------------------------------------------------

    private Path compileModule(String name, Map<String, String> sources, Path... modulePath) throws Exception {
        var result = compile(name, sources, modulePath);
        assertTrue(result.success(), "module " + name + " must compile: " + result.messages());
        return result.classes();
    }

    private Result compile(String name, Map<String, String> sources, Path... modulePath) throws Exception {
        return compile(name, sources, false, modulePath);
    }

    private Result compileOnClassPath(String name, Map<String, String> sources, Path... classPath) throws Exception {
        return compile(name, sources, true, classPath);
    }

    private Result compile(String name, Map<String, String> sources, boolean onClassPath, Path... modulePath)
            throws Exception {
        Path src = Files.createDirectories(tempDir.resolve(name + "-src"));
        var files = new ArrayList<Path>();
        for (var entry : sources.entrySet()) {
            Path file = src.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue());
            files.add(file);
        }
        var path = new LinkedHashSet<String>();
        for (var clazz : List.of(VaubanComponentProvider.class, HostBeans.class, ApplicationScoped.class,
                jakarta.inject.Inject.class, jakarta.annotation.Priority.class,
                jakarta.interceptor.Interceptor.class, jakarta.enterprise.lang.model.AnnotationInfo.class)) {
            path.add(Path.of(clazz.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        }
        for (var p : modulePath) {
            path.add(p.toString());
        }
        Path classes = Files.createDirectories(tempDir.resolve(name + "-classes"));
        Path generated = Files.createDirectories(tempDir.resolve(name + "-gen"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var options = List.of("--release", "25", "-proc:full", onClassPath ? "-classpath" : "--module-path",
                    String.join(File.pathSeparator, path), "-d", classes.toString(), "-s", generated.toString());
            var task = compiler.getTask(null, manager, diagnostics, options, null,
                    manager.getJavaFileObjectsFromPaths(files));
            task.setProcessors(List.of(new VaubanProcessor()));
            boolean success = task.call();
            var messages = new ArrayList<String>();
            for (var d : diagnostics.getDiagnostics()) {
                messages.add(d.getKind() + ": " + d.getMessage(null));
            }
            return new Result(success, messages, classes);
        }
    }

    private record Result(boolean success, List<String> messages, Path classes) {
    }
}
