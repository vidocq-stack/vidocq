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
package io.vidocq.jakartaee.foy.processor;

import io.vidocq.jakartaee.foy.spi.gen.WebComponent;
import jakarta.servlet.ServletSecurityElement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The generated companion carries the {@code @Inherited} {@code @ServletSecurity} of a superclass. */
class InheritedServletSecurityGenerationTest {

    private static final String GEN = "$$FoyComponent";

    @TempDir Path out;

    private static final String BASE = """
            package a;
            import jakarta.servlet.annotation.*;
            @ServletSecurity(value = @HttpConstraint(rolesAllowed = "admin"),
                             httpMethodConstraints = @HttpMethodConstraint(value = "POST", rolesAllowed = "writer"))
            public abstract class Base extends jakarta.servlet.http.HttpServlet {}
            """;

    private static ServletSecurityElement security(CompileHarness.Result r, String fqcn) throws Exception {
        var component = (WebComponent) r.loader().loadClass(fqcn + GEN).getConstructor().newInstance();
        ServletSecurityElement security = component.descriptor().servletSecurity();
        assertNotNull(security, fqcn + ": no servlet security: the servlet would be deployed unprotected");
        return security;
    }

    @Test
    void subclassesInheritTheConstraintOfTheirAbstractBase() throws Exception {
        var r = CompileHarness.compile(out, Map.of(
                "a.Base", BASE,
                "a.Plain", "package a; public class Plain extends Base {}",
                "a.Annotated", """
                        package a;
                        @jakarta.servlet.annotation.WebServlet("/sub")
                        public class Annotated extends Plain {}
                        """));
        assertTrue(r.success(), r.messages());
        for (String type : List.of("a.Plain", "a.Annotated")) {
            var security = security(r, type);
            assertEquals(List.of("admin"), List.of(security.getRolesAllowed()));
            assertEquals(List.of("POST"), List.copyOf(security.getMethodNames()));
        }
    }

    @Test
    void theNearestDeclarationReplacesTheInheritedOneEntirely() throws Exception {
        var r = CompileHarness.compile(out, Map.of(
                "a.Base", BASE,
                "a.Overriding", """
                        package a;
                        import jakarta.servlet.annotation.*;
                        @ServletSecurity(@HttpConstraint(rolesAllowed = "user"))
                        public class Overriding extends Base {}
                        """,
                "a.Below", "package a; public class Below extends Overriding {}"));
        assertTrue(r.success(), r.messages());
        for (String type : List.of("a.Overriding", "a.Below")) {
            var security = security(r, type);
            assertEquals(List.of("user"), List.of(security.getRolesAllowed()));
            assertTrue(security.getMethodNames().isEmpty(), "no merge with the base's methods");
        }
    }

    @Test
    void aBaseClassOfADependencyIsReadFromItsClassFile() throws Exception {
        var r = CompileHarness.processClasses(out, Map.of(
                "a.Base", BASE,
                "b.Sub", "package b; public class Sub extends a.Base {}"), List.of("b.Sub"));
        assertTrue(r.success(), r.messages());
        String generated = r.generatedSource("b.Sub" + GEN);
        assertTrue(generated.contains("withServletSecurity") && generated.contains("\"admin\""), generated);
        var compiled = CompileHarness.compileGenerated(out);
        assertTrue(compiled.success(), compiled.messages());
    }

    /** Generates one source file, so that a class extending it is unresolved in the first round. */
    @SupportedAnnotationTypes("*")
    private static final class SourceGenerator extends AbstractProcessor {
        private final String fqcn;
        private final String source;
        private boolean done;

        SourceGenerator(String fqcn, String source) {
            this.fqcn = fqcn;
            this.source = source;
        }

        @Override
        public SourceVersion getSupportedSourceVersion() {
            return SourceVersion.latestSupported();
        }

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
            if (!done) {
                done = true;
                try (Writer w = processingEnv.getFiler().createSourceFile(fqcn).openWriter()) {
                    w.write(source);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return false;
        }
    }

    @Test
    void theWalkStopsAtASuperclassNotYetResolved() throws Exception {
        var r = CompileHarness.compile(out, Map.of(
                "a.Base", BASE,
                "a.Sub", "package a; public class Sub extends Middle implements jakarta.servlet.Servlet {}"),
                new SourceGenerator("a.Middle", """
                        package a;
                        @jakarta.servlet.annotation.ServletSecurity(
                                @jakarta.servlet.annotation.HttpConstraint(rolesAllowed = "user"))
                        public class Middle extends Base {}
                        """));
        assertTrue(r.success(), r.messages());
        var sub = (WebComponent) r.loader().loadClass("a.Sub" + GEN).getConstructor().newInstance();
        assertNull(sub.descriptor().servletSecurity(),
                "no guess from above the unresolved class: the container reads the loaded superclasses");
        assertEquals(List.of("user"), List.of(security(r, "a.Middle").getRolesAllowed()));
    }

    @Test
    void onlyAServletInheritsTheConstraint() throws Exception {
        var r = CompileHarness.compile(out, Map.of(
                "a.Helper", """
                        package a;
                        import jakarta.servlet.annotation.*;
                        @ServletSecurity(@HttpConstraint(rolesAllowed = "admin"))
                        public class Helper {}
                        """,
                "a.Listener", """
                        package a;
                        public class Listener extends Helper implements jakarta.servlet.ServletContextListener {}
                        """,
                "a.MisusingBase", """
                        package a;
                        import jakarta.servlet.annotation.*;
                        @ServletSecurity(@HttpConstraint(value = ServletSecurity.EmptyRoleSemantic.DENY,
                                                         rolesAllowed = "admin"))
                        public abstract class MisusingBase implements jakarta.servlet.Filter {}
                        """,
                "a.Filtering", """
                        package a;
                        public class Filtering extends MisusingBase {
                            public void doFilter(jakarta.servlet.ServletRequest q, jakarta.servlet.ServletResponse s,
                                                 jakarta.servlet.FilterChain c) {}
                        }
                        """,
                "a.Own", """
                        package a;
                        @jakarta.servlet.annotation.ServletSecurity(
                                @jakarta.servlet.annotation.HttpConstraint(rolesAllowed = "own"))
                        public class Own implements jakarta.servlet.ServletContextListener {}
                        """));
        assertTrue(r.success(), r.messages());
        for (String type : List.of("a.Listener", "a.Filtering")) {
            var component = (WebComponent) r.loader().loadClass(type + GEN).getConstructor().newInstance();
            assertNull(component.descriptor().servletSecurity(), type);
        }
        assertEquals(List.of("own"), List.of(security(r, "a.Own").getRolesAllowed()), "the own annotation, as before");
    }
}
