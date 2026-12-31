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

import io.vidocq.jakartaee.vauban.processor.VaubanProcessor;
import io.vidocq.jakartaee.vauban.core.extensions.EnhancementPatchSerializer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.annotation.processing.Processor;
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
import java.util.Map;
import java.util.Properties;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * vauban#101: Maven compiles a module twice, the main sources then the tests, each with the processor. The test round
 * used to emit {@code <package>._VaubanComponents} again, from the test sources alone, and that class shadowed the
 * main round's when the tests ran: the main beans disappeared. The test round now emits
 * {@code _VaubanComponentsTests}, which the container picks up next to the main provider.
 */
@DisplayName("vauban#101: the test round's provider does not shadow the main one")
class TestRoundProviderTest {

    private static final String SERVICES = "META-INF/services/io.vidocq.jakartaee.vauban.api.VaubanComponentProvider";

    @TempDir
    Path tmp;

    private Path compile(String name, String source, Path output, Path extraClasspath) throws IOException {
        compileRound(name, output, extraClasspath == null ? List.of() : List.of(extraClasspath), List.of(), source);
        return output;
    }

    /**
     * Compiles {@code sources} (each with its own package declaration) into {@code output} with the processor, the
     * build compatible extensions {@code bces} injected, {@code extraClasspath} first on the class path; asserts the
     * compilation succeeds and returns its diagnostics.
     */
    private List<String> compileRound(String name, Path output, List<Path> extraClasspath, List<Class<?>> bces,
            String... sources) throws IOException {
        return compileRound(name, output, extraClasspath, bces, processor -> processor, sources);
    }

    /** As {@link #compileRound(String, Path, List, List, String...)}, the processor run as {@code runner} runs it. */
    private List<String> compileRound(String name, Path output, List<Path> extraClasspath, List<Class<?>> bces,
            Function<VaubanProcessor, Processor> runner, String... sources) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var files = new ArrayList<Path>();
        for (String source : sources) {
            String pkg = source.replaceAll("(?s).*?package ([\\w.]+);.*", "$1");
            Path src = tmp.resolve(name + "-src/" + pkg.replace('.', '/'));
            Files.createDirectories(src);
            String className = source.replaceAll("(?s).*?(?:class|@interface|interface) (\\w+).*", "$1");
            Path file = src.resolve(className + ".java");
            Files.writeString(file, source);
            files.add(file);
        }
        Files.createDirectories(output);
        var entries = new ArrayList<String>();
        extraClasspath.forEach(entry -> entries.add(entry.toString()));
        entries.add(resolveCompilationClasspath());
        String classpath = String.join(File.pathSeparator, entries);
        try (var fileManager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var task = compiler.getTask(null, fileManager, diagnostics,
                    List.of("-d", output.toString(), "--release", "25", "-classpath", classpath, "-proc:full"),
                    null, fileManager.getJavaFileObjectsFromPaths(files));
            var processor = new VaubanProcessor();
            if (!bces.isEmpty()) {
                processor.overrideBceClasses(bces);
            }
            task.setProcessors(List.of(runner.apply(processor)));
            var messages = new ArrayList<String>();
            boolean ok = task.call();
            diagnostics.getDiagnostics().forEach(d -> messages.add(d.getKind() + ": " + d.getMessage(null)));
            assertTrue(ok, "compilation failed: " + messages);
            return messages;
        }
    }

    private static final String MAIN_BEAN = """
            package com.acme.app;
            @jakarta.enterprise.context.ApplicationScoped
            public class Greeter {}
            """;

    private static final String TEST_BEAN = """
            package com.acme.app;
            @jakarta.enterprise.context.ApplicationScoped
            public class TestFixture {}
            """;

    @Test
    @DisplayName("the main round emits _VaubanComponents and registers it")
    void theMainRoundEmitsTheProvider() throws IOException {
        Path main = compile("main", MAIN_BEAN, tmp.resolve("classes"), null);

        assertTrue(Files.exists(main.resolve("com/acme/app/_VaubanComponents.class")));
        assertTrue(Files.readString(main.resolve(SERVICES)).contains("com.acme.app._VaubanComponents"));
    }

    @Test
    @DisplayName("the test round emits _VaubanComponentsTests, not a second _VaubanComponents")
    void theTestRoundEmitsItsOwnProvider() throws IOException {
        Path main = compile("main", MAIN_BEAN, tmp.resolve("classes"), null);

        Path test = compile("test", TEST_BEAN, tmp.resolve("test-classes"), main);

        assertTrue(Files.exists(test.resolve("com/acme/app/_VaubanComponentsTests.class")),
                () -> "the test round's provider has its own name; main round wrote " + listing(main)
                        + ", test round wrote " + listing(test));
        assertFalse(Files.exists(test.resolve("com/acme/app/_VaubanComponents.class")),
                "a second _VaubanComponents would shadow the main round's");
        Path services = test.resolve(SERVICES);
        assertFalse(Files.exists(services) && Files.readString(services).contains("_VaubanComponents"),
                "the container finds the test provider through the main one, not through a services entry");
    }

    /**
     * When the tests run, the test output patches the module and its {@code META-INF/vauban-beans.list} hides the
     * main one: the main beans vanished from discovery (Vidocq's mansart example lost {@code ProductRepository}).
     * The test round's list therefore carries the main round's beans too.
     */
    @Test
    @DisplayName("the test round's beans list also lists the main round's beans")
    void theTestRoundBeansListCarriesTheMainBeans() throws IOException {
        Path main = compile("main", MAIN_BEAN, tmp.resolve("classes"), null);

        Path test = compile("test", TEST_BEAN, tmp.resolve("test-classes"), main);

        String list = Files.readString(test.resolve("META-INF/vauban-beans.list"));
        assertTrue(list.contains("com.acme.app.TestFixture"), list);
        assertTrue(list.contains("com.acme.app.Greeter"), "the main bean must survive the shadowing: " + list);
        assertEquals(1L, list.lines().filter(l -> l.equals("com.acme.app.Greeter")).count(), list);
    }

    @Test
    @DisplayName("recompiling the main sources over their own stale output still emits _VaubanComponents")
    void aStaleMainOutputIsNotATestRound() throws IOException {
        Path main = compile("main", MAIN_BEAN, tmp.resolve("classes"), null);

        compile("main-again", MAIN_BEAN, main, main);

        assertTrue(Files.exists(main.resolve("com/acme/app/_VaubanComponents.class")));
        assertFalse(Files.exists(main.resolve("com/acme/app/_VaubanComponentsTests.class")),
                "the main provider found in the round's own output is not another round's");
    }

    // ---- BUG-20261210-150: the synthetic metadata of the test round carries the main round's ----

    private static final String SYNTHETIC = "META-INF/vauban-synthetic-metadata.properties";
    private static final String NOT_MERGED = "which is not merged";

    /** Registers a synthetic {@code String} bean: the main round's extension. */
    public static class MainSynthesis implements BuildCompatibleExtension {
        @Synthesis
        public void synthesise(SyntheticComponents components) {
            components.addBean(String.class).createWith(StringCreator.class).scope(ApplicationScoped.class);
        }
    }

    /** Registers a synthetic {@code Long} bean: the test round's extension. */
    public static class TestSynthesis implements BuildCompatibleExtension {
        @Synthesis
        public void synthesise(SyntheticComponents components) {
            components.addBean(Long.class).createWith(LongCreator.class).scope(ApplicationScoped.class);
        }
    }

    public static class StringCreator implements SyntheticBeanCreator<String> {
        @Override
        public String create(Instance<Object> lookup, Parameters params) {
            return "main";
        }
    }

    public static class LongCreator implements SyntheticBeanCreator<Long> {
        @Override
        public Long create(Instance<Object> lookup, Parameters params) {
            return 1L;
        }
    }

    /** The {@code bean.N.beanClass} values of the synthetic metadata under {@code output}. */
    private static List<String> syntheticBeanClasses(Path output) throws IOException {
        var props = new Properties();
        try (var in = Files.newInputStream(output.resolve(SYNTHETIC))) {
            props.load(in);
        }
        return props.stringPropertyNames().stream().filter(k -> k.matches("bean\\.\\d+\\.beanClass"))
                .map(props::getProperty).sorted().toList();
    }

    @Test
    @DisplayName("the test round's synthetic metadata also holds the main round's synthetic beans")
    void theTestRoundSyntheticMetadataCarriesTheMainOnes() throws IOException {
        Path main = tmp.resolve("classes");
        compileRound("main", main, List.of(), List.of(MainSynthesis.class), MAIN_BEAN);
        Path test = tmp.resolve("test-classes");

        var messages = compileRound("test", test, List.of(main), List.of(TestSynthesis.class), TEST_BEAN);

        assertEquals(List.of("java.lang.Long", "java.lang.String"), syntheticBeanClasses(test),
                () -> "main wrote " + listing(main) + ", test wrote " + listing(test));
        assertFalse(messages.stream().anyMatch(m -> m.contains(NOT_MERGED)), messages::toString);
    }

    /** Registers a synthetic {@code String} bean with a parameter that is not ASCII. */
    public static class AccentedSynthesis implements BuildCompatibleExtension {
        @Synthesis
        public void synthesise(SyntheticComponents components) {
            components.addBean(String.class).createWith(StringCreator.class).scope(ApplicationScoped.class)
                    .withParam("greeting", "caf\u00e9");
        }
    }

    @Test
    @DisplayName("a parameter that is not ASCII survives the merge of the synthetic metadata")
    void aNonAsciiParameterSurvivesTheMerge() throws IOException {
        Path main = tmp.resolve("classes");
        compileRound("main", main, List.of(), List.of(AccentedSynthesis.class), MAIN_BEAN);
        Path test = tmp.resolve("test-classes");

        compileRound("test", test, List.of(main), List.of(TestSynthesis.class), TEST_BEAN);

        var props = new Properties();
        try (var in = new java.io.InputStreamReader(Files.newInputStream(test.resolve(SYNTHETIC)),
                StandardCharsets.UTF_8)) {
            props.load(in);
        }
        assertTrue(props.values().stream().anyMatch(v -> v.toString().endsWith("caf\u00e9")), props::toString);
    }

    @Test
    @DisplayName("a test round alone with synthetic beans keeps its own metadata")
    void aTestRoundAloneKeepsItsSyntheticMetadata() throws IOException {
        Path main = compile("main", MAIN_BEAN, tmp.resolve("classes"), null);
        Path test = tmp.resolve("test-classes");

        compileRound("test", test, List.of(main), List.of(TestSynthesis.class), TEST_BEAN);

        assertEquals(List.of("java.lang.Long"), syntheticBeanClasses(test));
    }

    // ---- BUG-20261210-150: the enhancement patch of the test round carries the main round's ----

    private static final String PATCH = "META-INF/vauban-enhancements.properties";

    /** Adds {@code @RequestScoped} to every class annotated {@code @Named}, in either round. */
    public static class NamedScopeEnhancement implements BuildCompatibleExtension {
        @Enhancement(types = Object.class, withAnnotations = jakarta.inject.Named.class)
        public void addScope(ClassConfig clazz) {
            clazz.addAnnotation(RequestScoped.class);
        }
    }

    @Test
    @DisplayName("the test round's enhancement patch also holds the main round's enhanced classes")
    void theTestRoundEnhancementPatchCarriesTheMainOnes() throws IOException {
        Path main = tmp.resolve("classes");
        compileRound("main", main, List.of(), List.of(NamedScopeEnhancement.class), """
                package com.acme.app;
                @jakarta.inject.Named
                public class MainNamed {}
                """);
        Path test = tmp.resolve("test-classes");

        var messages = compileRound("test", test, List.of(main), List.of(NamedScopeEnhancement.class), """
                package com.acme.app;
                @jakarta.inject.Named
                public class TestNamed {}
                """);

        assertTrue(Files.isRegularFile(main.resolve(PATCH)), () -> "main wrote " + listing(main));
        Map<String, ?> patch;
        try (var in = Files.newInputStream(test.resolve(PATCH))) {
            patch = EnhancementPatchSerializer.read(in);
        }
        assertEquals(java.util.Set.of("com.acme.app.MainNamed", "com.acme.app.TestNamed"), patch.keySet());
        assertFalse(messages.stream().anyMatch(m -> m.contains(NOT_MERGED)), messages::toString);
    }

    // ---- in-process @VidocqTest: a stereotype of another module makes a test class a bean ----

    /**
     * The in-process {@code @VidocqTest} is a {@code @Stereotype} carrying {@code @Dependent}, declared in the
     * Vidocq JUnit module: the test round must take a class it annotates as a bean, read from a class file.
     */
    @Test
    @DisplayName("a stereotype declared in another module makes a test class a bean of the test round")
    void aStereotypeFromAnotherModuleMakesATestClassABean() throws IOException {
        Path lib = tmp.resolve("lib-classes");
        compileRound("lib", lib, List.of(), List.of(), """
                package com.acme.lib;
                @jakarta.enterprise.inject.Stereotype
                @jakarta.enterprise.context.Dependent
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE)
                public @interface InProcess {}
                """);
        Path main = tmp.resolve("classes");
        compileRound("main", main, List.of(lib), List.of(), MAIN_BEAN);
        Path test = tmp.resolve("test-classes");

        compileRound("test", test, List.of(main, lib), List.of(), """
                package com.acme.app;
                @com.acme.lib.InProcess
                public class GreeterTest {
                    @jakarta.inject.Inject Greeter greeter;
                }
                """);

        String list = Files.readString(test.resolve("META-INF/vauban-beans.list"));
        assertTrue(list.lines().anyMatch("com.acme.app.GreeterTest"::equals), list);
        assertTrue(Files.exists(test.resolve("com/acme/app/_VaubanComponentsTests.class")), () -> listing(test).toString());
    }

    // ---- BUG-20261222-21: Eclipse's compiler cannot say where the main provider lies ----

    /** Compiles {@code source} into {@code output} as Eclipse's compiler runs the processor. */
    private void compileInEclipse(String name, Path output, List<Path> extraClasspath, String source)
            throws IOException {
        compileRound(name, output, extraClasspath, List.of(), EclipseLikeProcessor::new, source);
    }

    /**
     * Eclipse compiles the tests of a project apart from its main sources, and reads the main classes from the
     * output folder with no file to give for them: the test round took the main provider for a type of unknown
     * origin and wrote a second {@code _VaubanComponents}, which Eclipse rejects as already defined.
     */
    @Test
    @DisplayName("Eclipse: the test round emits _VaubanComponentsTests, not a second _VaubanComponents")
    void theTestRoundInEclipseEmitsItsOwnProvider() throws IOException {
        Path main = tmp.resolve("classes");
        compileInEclipse("main", main, List.of(), MAIN_BEAN);
        Path test = tmp.resolve("test-classes");

        compileInEclipse("test", test, List.of(main), TEST_BEAN);

        assertTrue(Files.exists(test.resolve("com/acme/app/_VaubanComponentsTests.class")),
                () -> "main wrote " + listing(main) + ", test wrote " + listing(test));
        assertFalse(Files.exists(test.resolve("com/acme/app/_VaubanComponents.class")),
                "Eclipse rejects a second _VaubanComponents as already defined");
        assertFalse(Files.exists(test.resolve(SERVICES)), () -> "test wrote " + listing(test));
        String list = Files.readString(test.resolve("META-INF/vauban-beans.list"));
        assertTrue(list.lines().anyMatch("com.acme.app.Greeter"::equals), list);
        assertFalse(list.contains("_VaubanComponents"), list);
    }

    @Test
    @DisplayName("Eclipse: recompiling the main sources over their own output still emits _VaubanComponents")
    void aStaleMainOutputInEclipseIsNotATestRound() throws IOException {
        Path main = tmp.resolve("classes");
        compileInEclipse("main", main, List.of(), MAIN_BEAN);

        compileInEclipse("main-again", main, List.of(main), MAIN_BEAN);

        assertFalse(Files.exists(main.resolve("com/acme/app/_VaubanComponentsTests.class")), () -> listing(main).toString());
    }

    /**
     * Where Eclipse cannot say, only the main output the build tools' layout names tells a test round: a provider
     * of the same package on another output of the class path is another module's.
     */
    @Test
    @DisplayName("Eclipse: a provider of the package outside the main output does not make a test round")
    void aProviderOutsideTheMainOutputInEclipseIsNoMainOne() throws IOException {
        Path other = tmp.resolve("other/classes");
        compileInEclipse("other", other, List.of(), MAIN_BEAN);
        Files.createDirectories(tmp.resolve("classes"));
        Path test = tmp.resolve("test-classes");

        compileInEclipse("test", test, List.of(other), TEST_BEAN);

        assertTrue(Files.exists(test.resolve("com/acme/app/_VaubanComponents.class")), () -> listing(test).toString());
    }

    /** The files under {@code output}, relative to it, for a failure message. */
    private static List<String> listing(Path output) {
        try (var files = Files.walk(output)) {
            return files.filter(Files::isRegularFile).map(file -> output.relativize(file).toString()).sorted().toList();
        } catch (IOException e) {
            return List.of("unreadable: " + e);
        }
    }

    private static String resolveCompilationClasspath() {
        var paths = new java.util.LinkedHashSet<String>();
        var cp = System.getProperty("java.class.path");
        if (cp != null && !cp.isBlank()) {
            java.util.Collections.addAll(paths, cp.split(File.pathSeparator));
        }
        for (var clazz : List.of(jakarta.enterprise.context.ApplicationScoped.class,
                jakarta.inject.Inject.class,
                jakarta.interceptor.Interceptor.class,
                io.vidocq.jakartaee.vauban.api.ProxyLink.class)) {
            try {
                var location = clazz.getProtectionDomain().getCodeSource().getLocation();
                if (location != null) {
                    paths.add(Path.of(location.toURI()).toString());
                }
            } catch (Exception _) {
                // A class loaded from the platform layer has no file location — nothing to add.
            }
        }
        ModuleLayer.boot().configuration().modules().forEach(resolved ->
                resolved.reference().location().ifPresent(uri -> {
                    try {
                        if ("file".equals(uri.getScheme())) {
                            paths.add(Path.of(uri).toString());
                        }
                    } catch (Exception _) {
                        // Non-file module reference (jrt:) — not a classpath entry.
                    }
                }));
        return String.join(File.pathSeparator, paths);
    }
}
