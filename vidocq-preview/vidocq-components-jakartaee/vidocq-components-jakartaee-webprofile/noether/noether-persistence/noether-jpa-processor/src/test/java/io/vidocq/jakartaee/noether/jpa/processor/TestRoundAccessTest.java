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
package io.vidocq.jakartaee.noether.jpa.processor;

import static org.assertj.core.api.Assertions.assertThat;

import io.vidocq.jakartaee.noether.jpa.core.spi.ManagedAccess;
import io.vidocq.jakartaee.noether.jpa.core.spi.ManagedAccessProvider;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.Processor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import javax.tools.JavaFileObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Maven and Eclipse compile a module's tests apart from its main sources, the main classes on their path. A test
 * source that declares an entity in a package of main entities makes the test compilation write the provider of that
 * package again. javac writes it under the main name, and the copy hides the main one when the tests run: harmless,
 * the copy hands the main accesses over too, read from the main provider as for an incremental build. Eclipse refuses
 * a second class of the main name as already defined (BUG-20261222-32): there the test compilation writes
 * {@code _NoetherJpaAccessTests}, which hands over the accesses of the tests only, found next to the main provider.
 */
class TestRoundAccessTest {

    private static final String SERVICES = "META-INF/services/" + NoetherJpaProcessor.SPI;

    @TempDir
    Path out;

    @Test
    void javacWritesTheMainNameAgainAndTheCopyHandsTheMainAccessesOver() throws Exception {
        Compilation main = Compilation.onClassPath(out.resolve("module"), source("main", "First"));
        Compilation tests = Compilation.tests(main, List.of(new NoetherJpaProcessor()), source("test", "Second"));

        assertThat(tests.success()).as("%s", tests.diagnostics()).isTrue();
        assertThat(tests.classes().resolve("sample/" + NoetherJpaProcessor.PROVIDER + "Tests.class")).doesNotExist();
        assertThat(Compilation.accesses("sample", tests.classes(), main.classes()))
            .containsKeys("sample.First", "sample.Second");
    }

    /**
     * Eclipse's compiler reads the main classes of the project from its output folder with no file to give for them
     * ({@code Elements.getFileObjectOf} answers {@code null}).
     */
    @Test
    void eclipseNamesTheProviderOfTheTestsApart() throws Exception {
        Compilation main = Compilation.withProcessors(out.resolve("module"), List.of(eclipse()), source("main", "First"));
        Compilation tests = Compilation.tests(main, List.of(eclipse()), source("test", "Second"));

        assertThat(tests.success()).as("%s", tests.diagnostics()).isTrue();
        assertThat(tests.messages(javax.tools.Diagnostic.Kind.WARNING)).as("a test class cannot be declared")
            .noneMatch(message -> message.contains("provides"));
        assertThat(tests.classes().resolve("sample/" + NoetherJpaProcessor.PROVIDER + ".class"))
            .as("the main provider keeps its name alone").doesNotExist();
        assertThat(Files.readAllLines(tests.classes().resolve(SERVICES), StandardCharsets.UTF_8))
            .containsExactly("sample." + NoetherJpaProcessor.PROVIDER + "Tests");
        assertThat(types(tests, main)).containsExactlyInAnyOrder("sample.First", "sample.Second");
    }

    /** An incremental build of the main sources reads the classes it keeps from a folder no layout names a test one. */
    @Test
    void eclipseRebuildingPartOfTheMainSourcesKeepsTheMainName() {
        Compilation main = Compilation.withProcessors(out.resolve("first"), List.of(eclipse()), source("main", "First"));
        Compilation again = Compilation.incrementally(out.resolve("second"), main, List.of(eclipse()),
            source("more", "Second"));

        assertThat(again.success()).as("%s", again.diagnostics()).isTrue();
        assertThat(again.classes().resolve("sample/" + NoetherJpaProcessor.PROVIDER + ".class")).exists();
        assertThat(again.classes().resolve("sample/" + NoetherJpaProcessor.PROVIDER + "Tests.class")).doesNotExist();
    }

    /** The types of the accesses every provider the services files of {@code outputs} list hands over. */
    private static List<String> types(Compilation... outputs) throws Exception {
        URL[] urls = new URL[outputs.length];
        for (int i = 0; i < outputs.length; i++) {
            urls[i] = outputs[i].classes().toUri().toURL();
        }
        List<String> types = new ArrayList<>();
        try (URLClassLoader loader = new URLClassLoader(urls, TestRoundAccessTest.class.getClassLoader())) {
            for (Compilation output : outputs) {
                for (String name : Files.readAllLines(output.classes().resolve(SERVICES), StandardCharsets.UTF_8)) {
                    var provider = Class.forName(name, true, loader).asSubclass(ManagedAccessProvider.class)
                        .getConstructor().newInstance();
                    provider.accesses().stream().map(ManagedAccess::type).map(Class::getName).forEach(types::add);
                }
            }
        }
        return types;
    }

    private Path source(String root, String entity) {
        try {
            Path dir = Files.createDirectories(out.resolve(root).resolve("sample"));
            Files.writeString(dir.resolve(entity + ".java"), "package sample; @jakarta.persistence.Entity public class "
                + entity + " { @jakarta.persistence.Id public long id; public String name; }");
            return dir.getParent();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static Processor eclipse() {
        return new EclipseLike(new NoetherJpaProcessor());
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
                (proxy, method, args) -> "getElementUtils".equals(method.getName()) ? eclipse : method.invoke(env, args)));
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
