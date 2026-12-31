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

import io.vidocq.microprofile.ravel.spi.GeneratedConverters;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.Processor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Maven compiles a module twice, the main sources then the tests, each with the processor. A test source that injects
 * a converted type from a package of main injection points made the test compilation write a second
 * {@code _RavelConverters}: when the tests ran it hid the main one, whose types lost their generated converters, and
 * Eclipse, which compiles a project's tests apart from its main sources, refused it as already defined
 * (BUG-20261222-31). The test compilation now writes {@code _RavelConvertersTests}, found next to the main class.
 */
class TestRoundConvertersTest {

    private static final String SERVICES = "META-INF/services/io.vidocq.microprofile.ravel.spi.GeneratedConverters";

    private static final String MAIN = """
            package com.example.app;

            import org.eclipse.microprofile.config.inject.ConfigProperty;

            public class Consumer {
                @ConfigProperty(name = "timeout") java.time.Duration timeout;
            }
            """;

    private static final String TEST = """
            package com.example.app;

            import org.eclipse.microprofile.config.inject.ConfigProperty;

            public class ConsumerTest {
                @ConfigProperty(name = "home") java.net.URI home;
            }
            """;

    @TempDir
    Path dir;

    @Test
    void aTestCompilationNamesItsConvertersApartFromTheMainOnes() throws IOException {
        Path main = compile("classes", List.of(), new RavelProcessor(), MAIN);

        Path test = compile("test-classes", List.of(main), new RavelProcessor(), TEST);

        assertTrue(Files.isRegularFile(test.resolve("com/example/app/_RavelConvertersTests.class")));
        assertFalse(Files.exists(test.resolve("com/example/app/_RavelConverters.class")),
                "the main class keeps its name alone");
        assertEquals(List.of("com.example.app._RavelConvertersTests"),
                Files.readAllLines(test.resolve(SERVICES), StandardCharsets.UTF_8));
    }

    /**
     * Eclipse's compiler reads the main classes of the project from its output folder with no file to give for them
     * ({@code Elements.getFileObjectOf} answers {@code null}): the test compilation is told by its layout alone, Maven's
     * or Gradle's.
     */
    @Test
    void aTestCompilationInEclipseNamesItsConvertersApart() throws IOException {
        Path main = compile("classes", List.of(), new EclipseLike(new RavelProcessor()), MAIN);
        Path test = compile("test-classes", List.of(main), new EclipseLike(new RavelProcessor()), TEST);
        assertTrue(Files.isRegularFile(test.resolve("com/example/app/_RavelConvertersTests.class")));

        Path gradleMain = compile("build/classes/java/main", List.of(), new EclipseLike(new RavelProcessor()), MAIN);
        Path gradleTest = compile("build/classes/java/test", List.of(gradleMain), new EclipseLike(new RavelProcessor()),
                TEST);
        assertTrue(Files.isRegularFile(gradleTest.resolve("com/example/app/_RavelConvertersTests.class")));
    }

    @Test
    void theMainSourcesRecompiledOverTheirOwnOutputKeepTheMainName() throws IOException {
        Path main = compile("classes", List.of(), new RavelProcessor(), MAIN);

        compile("classes", List.of(main), new RavelProcessor(), MAIN);

        assertTrue(Files.isRegularFile(main.resolve("com/example/app/_RavelConverters.class")));
        assertFalse(Files.exists(main.resolve("com/example/app/_RavelConvertersTests.class")));
    }

    /** A package of a library jar is no main output: the compilation keeps the main name. */
    @Test
    void aConvertersClassInAJarIsALibrarys() throws IOException {
        Path main = compile("classes", List.of(), new RavelProcessor(), MAIN);
        Path jar = dir.resolve("library.jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("com/example/app/_RavelConverters.class"));
            zip.write(Files.readAllBytes(main.resolve("com/example/app/_RavelConverters.class")));
            zip.closeEntry();
        }

        Path app = compile("app-classes", List.of(jar), new RavelProcessor(), TEST);

        assertTrue(Files.isRegularFile(app.resolve("com/example/app/_RavelConverters.class")));

        Path eclipse = compile("eclipse-classes", List.of(jar), new EclipseLike(new RavelProcessor()), TEST);
        assertTrue(Files.isRegularFile(eclipse.resolve("com/example/app/_RavelConverters.class")),
                "Eclipse gives no file for a class of a jar, and no layout names the output a test one");
    }

    @Test
    void theTestsRunWithTheConvertersOfTheMainAndOfTheTestTypes() throws Exception {
        Path main = compile("classes", List.of(), new RavelProcessor(), MAIN);
        Path test = compile("test-classes", List.of(main), new RavelProcessor(), TEST);

        // The tests' class path: the test output first, then the main output, as Surefire orders them.
        try (var loader = new URLClassLoader(new URL[] {test.toUri().toURL(), main.toUri().toURL()},
                TestRoundConvertersTest.class.getClassLoader())) {
            var all = new ArrayList<GeneratedConverters>();
            ServiceLoader.load(GeneratedConverters.class, loader).forEach(all::add);
            assertTrue(all.stream().map(c -> c.converter(java.time.Duration.class)).anyMatch(Objects::nonNull),
                    "the main type");
            assertTrue(all.stream().map(c -> c.converter(java.net.URI.class)).anyMatch(Objects::nonNull),
                    "the test type");
        }
    }

    /** Compiles {@code source} into {@code dir/<output>} with {@code processor}, {@code classPath} on the path. */
    private Path compile(String output, List<Path> classPath, Processor processor, String source) throws IOException {
        Path out = Files.createDirectories(dir.resolve(output));
        Path generated = Files.createDirectories(dir.resolve(output + "-generated"));
        Path file = dir.resolve(output + "-src").resolve(source.lines().filter(l -> l.startsWith("public class "))
                .findFirst().orElseThrow().replaceAll("public class (\\w+).*", "$1") + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source, StandardCharsets.UTF_8);
        var path = new ArrayList<String>();
        classPath.forEach(p -> path.add(p.toString()));
        path.add(System.getProperty("java.class.path"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var task = compiler.getTask(null, files, diagnostics,
                    List.of("-d", out.toString(), "-s", generated.toString(), "-proc:full",
                            "-classpath", String.join(File.pathSeparator, path)),
                    null, files.getJavaFileObjectsFromPaths(List.of(file)));
            task.setProcessors(List.of(processor));
            assertTrue(task.call(), () -> "compilation failed: " + diagnostics.getDiagnostics());
        }
        return out;
    }

    /**
     * Runs {@code delegate} with an {@link Elements} that answers {@link Elements#getFileObjectOf} for a class read
     * as Eclipse's compiler does (JDT 3.47): {@code null} for one read from a directory, a
     * {@link java.nio.file.FileSystemNotFoundException} for one read from a jar.
     */
    private static final class EclipseLike extends AbstractProcessor {

        private final AbstractProcessor delegate;

        EclipseLike(AbstractProcessor delegate) {
            this.delegate = delegate;
        }

        @Override
        public synchronized void init(ProcessingEnvironment env) {
            super.init(env);
            Elements elements = env.getElementUtils();
            Elements eclipse = (Elements) Proxy.newProxyInstance(Elements.class.getClassLoader(),
                    new Class<?>[] {Elements.class}, (proxy, method, args) -> {
                        Object value = method.invoke(elements, args);
                        if ("getFileObjectOf".equals(method.getName()) && value instanceof JavaFileObject file
                                && file.getKind() == JavaFileObject.Kind.CLASS) {
                            if (!"file".equals(file.toUri().getScheme())) {
                                throw new java.nio.file.FileSystemNotFoundException(file.toUri().toString());
                            }
                            return null;
                        }
                        return value;
                    });
            delegate.init((ProcessingEnvironment) Proxy.newProxyInstance(
                    ProcessingEnvironment.class.getClassLoader(), new Class<?>[] {ProcessingEnvironment.class},
                    (proxy, method, args) -> "getElementUtils".equals(method.getName())
                            ? eclipse : method.invoke(env, args)));
        }

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
            delegate.process(annotations, round);
            return false;
        }

        @Override
        public Set<String> getSupportedAnnotationTypes() {
            return delegate.getSupportedAnnotationTypes();
        }

        @Override
        public SourceVersion getSupportedSourceVersion() {
            return delegate.getSupportedSourceVersion();
        }
    }
}
