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

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;
import io.vidocq.jakartaee.vauban.processor.VaubanProcessor;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.spi.DefinitionException;
import jakarta.inject.Named;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code InjectionPoint} injected into a bean that is not {@code @Dependent} is a definition error (CDI 4.1,
 * "Injection point metadata"): the processor fails the compilation, and the container refuses to start what a
 * compilation let through, its extensions run at start or frozen. {@code InjectionPointMetadataScopeTest} covers the
 * start alone.
 */
@DisplayName("BUG-20261222-60 - InjectionPoint in a bean that is not @Dependent, at build and frozen")
class InjectionPointMetadataScopeCompileTest {

    private static final String ILLEGAL = "Illegal injection of InjectionPoint into a bean that is not @Dependent: ";

    private static final String SCOPED_BY_THE_EXTENSION =
            "@Named public class Part { @Inject InjectionPoint point; }";

    @TempDir
    Path workDir;

    /**
     * As Cassini's {@code CassiniScopeExtension}: here a class annotated {@code @Named}
     * and nothing else gets {@code @RequestScoped}.
     */
    public static class RequestScopeExtension implements BuildCompatibleExtension {
        @Enhancement(types = Object.class, withAnnotations = Named.class)
        public void addScope(ClassConfig clazz) {
            clazz.addAnnotation(RequestScoped.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@RequestScoped public class Part { @Inject InjectionPoint point; }",
            "@Singleton public class Part { @Inject InjectionPoint point; }",
            "@ApplicationScoped public class Part { Part() { } @Inject Part(InjectionPoint point) { } }",
            "@ApplicationScoped public class Part { @Inject void init(InjectionPoint point) { } }",
            "@ApplicationScoped public class Part { void on(@Observes String event, InjectionPoint point) { } }",
            "@Dependent public class Part { @Produces @RequestScoped Runnable make(InjectionPoint point) {"
                    + " return () -> { }; } }",
            "@ApplicationScoped public class Part extends Base { }"})
    @DisplayName("fails the compilation")
    void failsTheCompilation(String part) throws IOException {
        var built = ProcessorCompiler.compile(workDir, sources(part));

        assertFalse(built.success(), "the compilation succeeded");
        assertTrue(built.messages().stream().anyMatch(m -> m.startsWith("ERROR: [Vauban] " + ILLEGAL)
                && m.contains("p.Part")), () -> String.join("\n", built.messages()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@Dependent public class Part extends Base { @Inject Part(InjectionPoint point) { } }",
            "@ApplicationScoped public class Part { @Produces Runnable make(InjectionPoint point) {"
                    + " return () -> { }; } }"})
    @DisplayName("a @Dependent bean, and a @Dependent producer of a scoped class, compile")
    void aDependentBeanCompiles(String part) throws IOException {
        var built = ProcessorCompiler.compile(workDir, sources(part));

        assertTrue(built.success(), () -> String.join("\n", built.messages()));
        assertFalse(built.mentions(ILLEGAL), () -> String.join("\n", built.messages()));
    }

    @Test
    @DisplayName("the scope an extension adds fails the compilation, and the start of what it let through")
    void theScopeAnExtensionAddsCountsAtBuild() throws IOException {
        var sources = sources(SCOPED_BY_THE_EXTENSION);
        var refused = ProcessorCompiler.compile(workDir.resolve("refused"), sources, List.of(), extended());
        assertFalse(refused.success(), "the compilation succeeded");
        assertTrue(refused.mentions(ILLEGAL + "field Part.point"), () -> String.join("\n", refused.messages()));

        var unvalidated = ProcessorCompiler.compile(workDir.resolve("unvalidated"), sources,
                List.of("-Avauban.validation=false"), extended());
        assertTrue(unvalidated.success(), () -> String.join("\n", unvalidated.messages()));
        try (var loader = loader(unvalidated)) {
            assertRefused(VaubanContainer.builder().classLoader(loader).scanClasspath());
        }
    }

    @Test
    @DisplayName("the start refuses the scope an extension the build froze adds")
    void theScopeAFrozenExtensionAddsCounts() throws Exception {
        var built = ProcessorCompiler.compile(workDir, sources(SCOPED_BY_THE_EXTENSION));
        assertTrue(built.success(), () -> String.join("\n", built.messages()));

        try (var loader = loader(built)) {
            var outcome = deployment(loader).freezeExtensions(built.classes());
            assertTrue(outcome.frozen(), outcome.reason());
            assertEquals(List.of(), outcome.startExtensions());
        }
        try (var loader = loader(built)) {
            assertRefused(deployment(loader));
        }
    }

    private static VaubanContainerBuilder deployment(ClassLoader loader) throws ClassNotFoundException {
        return VaubanContainer.builder().classLoader(loader).addBeanClass(loader.loadClass("p.Part"))
                .addBeanClass(RequestScopeExtension.class);
    }

    private static void assertRefused(VaubanContainerBuilder builder) {
        var refused = assertThrows(DefinitionException.class, builder::build, "the container started");
        assertTrue(refused.getMessage().contains(ILLEGAL + "field Part.point"), refused::getMessage);
    }

    private static VaubanProcessor extended() {
        var processor = new VaubanProcessor();
        processor.overrideBceClasses(List.of(RequestScopeExtension.class));
        return processor;
    }

    private URLClassLoader loader(ProcessorCompiler.Result result) throws IOException {
        return new URLClassLoader(new URL[] {result.classes().toUri().toURL()}, getClass().getClassLoader());
    }

    /** {@code part}, the class {@code p.Part}, and the class it may extend, which is no bean. */
    private static Map<String, String> sources(String part) {
        var header = """
                package p;
                import jakarta.enterprise.context.*;
                import jakarta.enterprise.event.Observes;
                import jakarta.enterprise.inject.Produces;
                import jakarta.enterprise.inject.spi.InjectionPoint;
                import jakarta.inject.*;
                """;
        var sources = new LinkedHashMap<String, String>();
        sources.put("p/Base.java", header + "public class Base { @Inject InjectionPoint inherited; }\n");
        sources.put("p/Part.java", header + part + "\n");
        return sources;
    }
}
