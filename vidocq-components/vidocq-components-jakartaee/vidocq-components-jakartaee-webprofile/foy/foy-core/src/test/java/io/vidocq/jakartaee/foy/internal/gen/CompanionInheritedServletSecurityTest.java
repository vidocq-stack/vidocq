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
package io.vidocq.jakartaee.foy.internal.gen;

import io.vidocq.jakartaee.foy.internal.gen.WebComponentRegistry.Tier;
import io.vidocq.jakartaee.foy.spi.gen.WebComponent;
import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor;
import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor.Kind;
import jakarta.servlet.HttpConstraintElement;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.annotation.HttpConstraint;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.annotation.ServletSecurity.EmptyRoleSemantic;
import jakarta.servlet.http.HttpServlet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.spi.ToolProvider;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A companion without servlet security, as foy-processor 0.5.0 generated for the subclass of a secured
 * servlet, or as one generated before the class or a library superclass got its constraint: the
 * {@code @ServletSecurity} of the loaded class chain is resolved at runtime.
 */
class CompanionInheritedServletSecurityTest {

    @ServletSecurity(@HttpConstraint(rolesAllowed = "admin"))
    public abstract static class SecuredBase extends HttpServlet {}

    private static WebComponentDescriptor servlet(String name) {
        return WebComponentDescriptor.plain().withKind(Kind.SERVLET).withName(name);
    }

    public static class Old extends SecuredBase {}

    public static final class Old$$FoyComponent implements WebComponent {
        @Override public Class<?> type() { return Old.class; }
        @Override public WebComponentDescriptor descriptor() { return servlet("old"); }
        @Override public Object newInstance() { return new Old(); }
    }

    @ServletSecurity(@HttpConstraint(rolesAllowed = "user"))
    public abstract static class UserBase extends SecuredBase {}

    public static class BelowUser extends UserBase {}

    public static final class BelowUser$$FoyComponent implements WebComponent {
        @Override public Class<?> type() { return BelowUser.class; }
        @Override public WebComponentDescriptor descriptor() { return servlet("below"); }
        @Override public Object newInstance() { return new BelowUser(); }
    }

    @ServletSecurity
    public static class Opened extends SecuredBase {}

    /** As generated for an empty {@code @ServletSecurity}: an element that constrains nothing. */
    public static final class Opened$$FoyComponent implements WebComponent {
        @Override public Class<?> type() { return Opened.class; }
        @Override public WebComponentDescriptor descriptor() {
            return servlet("opened").withServletSecurity(new ServletSecurityElement(new HttpConstraintElement()));
        }
        @Override public Object newInstance() { return new Opened(); }
    }

    @ServletSecurity(@HttpConstraint(rolesAllowed = "admin"))
    public static class SecuredHelper {}

    public static class HelperListener extends SecuredHelper implements ServletContextListener {}

    public static final class HelperListener$$FoyComponent implements WebComponent {
        @Override public Class<?> type() { return HelperListener.class; }
        @Override public WebComponentDescriptor descriptor() {
            return WebComponentDescriptor.plain().withKind(Kind.LISTENER);
        }
        @Override public Object newInstance() { return new HelperListener(); }
    }

    @ServletSecurity(@HttpConstraint(rolesAllowed = "own"))
    public static class AnnotatedSince extends HttpServlet {}

    /** As generated from an earlier version of the class, before it got its constraint. */
    public static final class AnnotatedSince$$FoyComponent implements WebComponent {
        @Override public Class<?> type() { return AnnotatedSince.class; }
        @Override public WebComponentDescriptor descriptor() { return servlet("since"); }
        @Override public Object newInstance() { return new AnnotatedSince(); }
    }

    @ServletSecurity(@HttpConstraint(rolesAllowed = "own"))
    public static class NarrowedSince extends SecuredBase {}

    /** As {@link AnnotatedSince$$FoyComponent}, below a secured superclass. */
    public static final class NarrowedSince$$FoyComponent implements WebComponent {
        @Override public Class<?> type() { return NarrowedSince.class; }
        @Override public WebComponentDescriptor descriptor() { return servlet("narrowed"); }
        @Override public Object newInstance() { return new NarrowedSince(); }
    }

    private final WebComponentRegistry registry = WebComponentRegistry.forClassLoader(getClass().getClassLoader());

    private List<String> roles(Class<?> type) {
        ServletSecurityElement security = registry.lookup(type).descriptor().servletSecurity();
        assertNotNull(security, "no servlet security: the servlet would be deployed unprotected");
        return List.of(security.getRolesAllowed());
    }

    @Test
    void aCompanionWithoutSecurityGetsTheInheritedConstraint() {
        assertEquals(List.of("admin"), roles(Old.class));
        var component = registry.lookup(Old.class);
        assertEquals(Tier.GENERATED_CLASS, registry.tierOf(Old.class));
        assertEquals("old", component.descriptor().name());
        assertSame(Old.class, component.type());
        assertInstanceOf(Old.class, component.newInstance());
    }

    @Test
    void theNearestSuperclassDeclarationWins() {
        assertEquals(List.of("user"), roles(BelowUser.class));
    }

    @Test
    void aConstraintAddedToTheClassSinceItsCompanionWasGeneratedApplies() {
        assertEquals(List.of("own"), roles(AnnotatedSince.class));
        assertEquals(Tier.GENERATED_CLASS, registry.tierOf(AnnotatedSince.class));
    }

    @Test
    void theClassOwnConstraintAddedSinceWinsOverTheSuperclassOne() {
        assertEquals(List.of("own"), roles(NarrowedSince.class));
    }

    @Test
    void theClassOwnEmptyAnnotationRecordedByTheCompanionWins() {
        assertEquals(List.of(), roles(Opened.class));
        assertEquals(EmptyRoleSemantic.PERMIT,
                registry.lookup(Opened.class).descriptor().servletSecurity().getEmptyRoleSemantic());
    }

    @Test
    void aCompanionOfAnotherComponentThanAServletIsLeftAlone() {
        assertNull(registry.lookup(HelperListener.class).descriptor().servletSecurity());
        assertEquals(Tier.GENERATED_CLASS, registry.tierOf(HelperListener.class));
    }

    @Test
    void aServiceProviderWithoutSecurityGetsTheInheritedConstraint(@TempDir Path tmp) throws Exception {
        Path src = Files.createDirectories(tmp.resolve("src/dep"));
        Path out = Files.createDirectories(tmp.resolve("out"));
        Files.writeString(src.resolve("Base.java"), """
                package dep;
                @jakarta.servlet.annotation.ServletSecurity(
                        @jakarta.servlet.annotation.HttpConstraint(rolesAllowed = "admin"))
                public abstract class Base extends jakarta.servlet.http.HttpServlet {}
                """);
        Files.writeString(src.resolve("Sub.java"), "package dep; public class Sub extends Base {}");
        Files.writeString(src.resolve("Provider.java"), """
                package dep;
                import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor;
                public class Provider implements io.vidocq.jakartaee.foy.spi.gen.WebComponent {
                    public Class<?> type() { return Sub.class; }
                    public WebComponentDescriptor descriptor() { return WebComponentDescriptor.plain(); }
                    public Object newInstance() { return new Sub(); }
                }
                """);
        String classPath = Path.of(root(WebComponent.class).toURI()) + java.io.File.pathSeparator
                + Path.of(root(HttpServlet.class).toURI());
        int rc = ToolProvider.findFirst("javac").orElseThrow().run(System.out, System.err,
                "-proc:none", "--class-path", classPath, "-d", out.toString(), src.resolve("Base.java").toString(),
                src.resolve("Sub.java").toString(), src.resolve("Provider.java").toString());
        assertEquals(0, rc, "the dependency must compile");
        Path services = Files.createDirectories(out.resolve("META-INF/services"));
        Files.writeString(services.resolve(WebComponent.class.getName()), "dep.Provider\n");

        try (var loader = new URLClassLoader(new URL[]{out.toUri().toURL()}, getClass().getClassLoader())) {
            var dependency = WebComponentRegistry.forClassLoader(loader);
            Class<?> sub = loader.loadClass("dep.Sub");
            var security = dependency.lookup(sub).descriptor().servletSecurity();
            assertEquals(Tier.SERVICE_LOADER, dependency.tierOf(sub));
            assertNotNull(security, "no servlet security: the servlet would be deployed unprotected");
            assertEquals(List.of("admin"), List.of(security.getRolesAllowed()));
        }
    }

    /** The class path root (directory or jar) a class was loaded from. */
    private static URL root(Class<?> type) throws Exception {
        String resource = type.getName().replace('.', '/') + ".class";
        String url = type.getResource("/" + resource).toString();
        String base = url.substring(0, url.length() - resource.length());
        if (base.startsWith("jar:")) {
            base = base.substring("jar:".length(), base.length() - "!/".length());
        }
        return URI.create(base).toURL();
    }
}
