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
package io.vidocq.jakartaee.mansart.data.tests;

import io.vidocq.jakartaee.mansart.data.core.Generated;
import io.vidocq.jakartaee.mansart.data.processor.MansartProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import javax.tools.JavaFileObject;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Maven compiles a module twice, the main sources then the tests, each with the processor. A test source that declares
 * an entity in a package of main entities made the test compilation write a second {@code _MansartComponents}: when
 * the tests ran it hid the main one, whose entities lost their generated models, and Eclipse, which compiles a project's
 * tests apart from its main sources, refused it as already defined (BUG-20261222-30). The test compilation now writes
 * {@code _MansartComponentsTests}, found next to the main class.
 */
class TestRoundComponentsTest {

    private static final String SERVICES = "META-INF/services/io.vidocq.jakartaee.mansart.data.core.GeneratedComponents";

    private static final String[] MAIN = {
            "demo.Book", """
                    package demo;

                    import jakarta.persistence.Entity;
                    import jakarta.persistence.Id;

                    @Entity
                    public class Book {
                        @Id
                        public Long id;
                        public String title;
                    }
                    """,
            "demo.Books", """
                    package demo;

                    import jakarta.data.repository.BasicRepository;
                    import jakarta.data.repository.Repository;

                    @Repository
                    public interface Books extends BasicRepository<Book, Long> {
                    }
                    """};

    private static final String[] TEST = {
            "demo.Shelf", """
                    package demo;

                    import jakarta.persistence.Entity;
                    import jakarta.persistence.Id;

                    @Entity
                    public class Shelf {
                        @Id
                        public Long id;
                    }
                    """};

    @TempDir
    Path out;

    @Test
    void aTestCompilationNamesItsComponentsApartFromTheMainOnes() throws IOException {
        var main = compile("classes", List.of(), new MansartProcessor(), MAIN);

        var test = compile("test-classes", List.of(main.classes()), new MansartProcessor(), TEST);

        assertThat(test.classes().resolve("demo/_MansartComponentsTests.class")).exists();
        assertThat(test.classes().resolve("demo/_MansartComponents.class"))
                .as("the main class keeps its name alone").doesNotExist();
        assertThat(Files.readAllLines(test.classes().resolve(SERVICES), StandardCharsets.UTF_8))
                .containsExactly("demo._MansartComponentsTests");
    }

    /**
     * Eclipse's compiler reads the main classes of the project from its output folder with no file to give for them
     * ({@code Elements.getFileObjectOf} answers {@code null}): the test compilation is told by its layout alone.
     */
    @Test
    void aTestCompilationInEclipseNamesItsComponentsApart() throws IOException {
        var main = compile("classes", List.of(), new EclipseLike(new MansartProcessor()), MAIN);

        var test = compile("test-classes", List.of(main.classes()), new EclipseLike(new MansartProcessor()), TEST);

        assertThat(test.classes().resolve("demo/_MansartComponentsTests.class")).exists();
        assertThat(test.classes().resolve("demo/_MansartComponents.class")).doesNotExist();

        var gradleMain = compile("build/classes/java/main", List.of(), new EclipseLike(new MansartProcessor()), MAIN);
        var gradleTest = compile("build/classes/java/test", List.of(gradleMain.classes()),
                new EclipseLike(new MansartProcessor()), TEST);
        assertThat(gradleTest.classes().resolve("demo/_MansartComponentsTests.class")).as("Gradle's layout").exists();

        var other = compile("bin", List.of(main.classes()), new EclipseLike(new MansartProcessor()), TEST);
        assertThat(other.classes().resolve("demo/_MansartComponents.class"))
                .as("an output no build tool lays out is no test output").exists();
    }

    @Test
    void theMainSourcesRecompiledOverTheirOwnOutputKeepTheMainName() throws IOException {
        var main = compile("classes", List.of(), new MansartProcessor(), MAIN);

        var again = compile("classes", List.of(main.classes()), new MansartProcessor(), MAIN);

        assertThat(again.classes().resolve("demo/_MansartComponents.class")).exists();
        assertThat(again.classes().resolve("demo/_MansartComponentsTests.class")).doesNotExist();
    }

    /** A package of a library jar is no main output: the compilation keeps the main name. */
    @Test
    void aComponentsClassInAJarIsALibrarys() throws Exception {
        var main = compile("classes", List.of(), new MansartProcessor(), MAIN);
        Path jar = out.resolve("library.jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("demo/_MansartComponents.class"));
            zip.write(Files.readAllBytes(main.classes().resolve("demo/_MansartComponents.class")));
            zip.closeEntry();
        }

        var app = compile("app-classes", List.of(jar), new MansartProcessor(), TEST);

        assertThat(app.classes().resolve("demo/_MansartComponents.class")).exists();

        var eclipse = compile("eclipse-classes", List.of(jar), new EclipseLike(new MansartProcessor()), TEST);
        assertThat(eclipse.classes().resolve("demo/_MansartComponents.class"))
                .as("Eclipse gives no file for a class of a jar, and no layout names the output a test one").exists();
    }

    @Test
    void theTestsRunWithTheModelsOfTheMainAndOfTheTestEntities() throws Exception {
        var main = compile("classes", List.of(), new MansartProcessor(), MAIN);
        var test = compile("test-classes", List.of(main.classes()), new MansartProcessor(), TEST);

        // The tests' class path: the test output first, then the main output, as Surefire orders them.
        try (var loader = new URLClassLoader(new URL[] {test.classes().toUri().toURL(), main.classes().toUri().toURL()},
                TestRoundComponentsTest.class.getClassLoader())) {
            assertThat(Generated.model(loader.loadClass("demo.Book"))).as("the main entity").isNotNull();
            assertThat(Generated.model(loader.loadClass("demo.Shelf"))).as("the test entity").isNotNull();
        }
    }

    private InProcessCompilation.Result compile(String output, List<Path> classPath,
                                                javax.annotation.processing.Processor processor, String... sources)
            throws IOException {
        var result = InProcessCompilation.compileInto(out, output, classPath, processor, sources);
        assertThat(result.errors()).isEmpty();
        assertThat(result.success()).isTrue();
        return result;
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
        public Set<String> getSupportedOptions() {
            return delegate.getSupportedOptions();
        }

        @Override
        public SourceVersion getSupportedSourceVersion() {
            return delegate.getSupportedSourceVersion();
        }
    }
}
