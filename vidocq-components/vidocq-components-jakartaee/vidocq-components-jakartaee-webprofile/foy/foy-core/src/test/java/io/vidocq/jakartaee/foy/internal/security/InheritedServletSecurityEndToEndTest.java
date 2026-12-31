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
package io.vidocq.jakartaee.foy.internal.security;

import io.vidocq.jakartaee.foy.internal.boot.ComponentFactory;
import io.vidocq.jakartaee.foy.internal.boot.DescriptorMerger;
import io.vidocq.jakartaee.foy.internal.boot.DescriptorMerger.AnnotatedComponents;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.internal.gen.RegistryComponentFactory;
import io.vidocq.jakartaee.foy.internal.webxml.WebXmlParser;
import io.vidocq.jakartaee.foy.spi.gen.WebComponent;
import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor;
import jakarta.servlet.HttpConstraintElement;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletContainerInitializer;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.annotation.HttpConstraint;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.annotation.ServletSecurity.TransportGuarantee;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.vidocq.jakartaee.foy.internal.security.SecureApp.constraint;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A servlet whose superclass carries {@code @ServletSecurity} is protected, whatever declares it
 * (Servlet 6.1 section 13.4.1: the annotation is {@code @Inherited}).
 */
class InheritedServletSecurityEndToEndTest {

    @ServletSecurity(@HttpConstraint(rolesAllowed = "admin"))
    public abstract static class SecuredBase extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write("secret for " + req.getRemoteUser());
        }
    }

    @WebServlet("/annotated")
    public static class AnnotatedSub extends SecuredBase {}

    public static class XmlSub extends SecuredBase {}

    public static class OldlyCompiled extends SecuredBase {}

    /** As foy-processor 0.5.0 generated it: no servlet security. */
    public static final class OldlyCompiled$$FoyComponent implements WebComponent {
        @Override public Class<?> type() { return OldlyCompiled.class; }
        @Override public WebComponentDescriptor descriptor() { return WebComponentDescriptor.plain(); }
        @Override public Object newInstance() { return new OldlyCompiled(); }
    }

    private static final ClassLoader LOADER = InheritedServletSecurityEndToEndTest.class.getClassLoader();

    private static void assertProtected(SecureApp app, String path) throws Exception {
        var anonymous = app.get(path);
        assertEquals(401, anonymous.statusCode(), anonymous::body);
        assertEquals(403, app.send("GET", path, "bob:b-secret").statusCode());
        var admin = app.send("GET", path, "alice:a-secret");
        assertEquals(200, admin.statusCode());
        assertEquals("secret for alice", admin.body());
    }

    private static List<ComponentFactory> factories() {
        return List.of(RegistryComponentFactory.forClassLoader(LOADER), ComponentFactory.reflective(LOADER));
    }

    @Test
    void anAnnotatedServletIsProtectedByItsSuperclass() throws Exception {
        for (var factory : factories()) {
            var found = AnnotatedComponents.fromDescriptors(List.of(AnnotatedSub.class), factory::descriptor,
                    (type, base) -> () -> instance(factory, type));
            var builder = WebAppModel.builder("/");
            found.servlets().forEach(builder::servlet);
            try (var app = new SecureApp(builder.build())) {
                assertProtected(app, "/annotated");
            }
        }
    }

    @Test
    void aWebXmlServletIsProtectedByItsSuperclass() throws Exception {
        String webXml = """
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
                  <servlet><servlet-name>x</servlet-name><servlet-class>%s</servlet-class></servlet>
                  <servlet-mapping><servlet-name>x</servlet-name><url-pattern>/xml</url-pattern></servlet-mapping>
                </web-app>""".formatted(XmlSub.class.getName());
        for (var factory : factories()) {
            var builder = WebAppModel.builder("/");
            DescriptorMerger.merge(WebXmlParser.parse(new ByteArrayInputStream(webXml.getBytes(StandardCharsets.UTF_8))),
                    AnnotatedComponents.none(), factory, builder);
            try (var app = new SecureApp(builder.build())) {
                assertProtected(app, "/xml");
            }
        }
    }

    @Test
    void aServletWithACompanionBuiltBeforeTheFixIsProtected() throws Exception {
        String webXml = """
                <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
                  <servlet><servlet-name>old</servlet-name><servlet-class>%s</servlet-class></servlet>
                  <servlet-mapping><servlet-name>old</servlet-name><url-pattern>/old</url-pattern></servlet-mapping>
                </web-app>""".formatted(OldlyCompiled.class.getName());
        var builder = WebAppModel.builder("/");
        DescriptorMerger.merge(WebXmlParser.parse(new ByteArrayInputStream(webXml.getBytes(StandardCharsets.UTF_8))),
                AnnotatedComponents.none(), RegistryComponentFactory.forClassLoader(LOADER), builder);
        try (var app = new SecureApp(builder.build())) {
            assertProtected(app, "/old");
        }
    }

    @Test
    void aServletRegisteredByClassOrAsARuntimeSubclassInstanceIsProtected() throws Throwable {
        // The instance of a class without class bytes, as a proxy or an intercepted subclass may be.
        Servlet runtimeSubclass = runtimeSubclass();
        ServletContainerInitializer sci = (classes, ctx) -> {
            ctx.addServlet("byClass", XmlSub.class).addMapping("/by-class");
            ctx.addServlet("byInstance", runtimeSubclass).addMapping("/by-instance");
        };
        try (var app = new SecureApp(WebAppModel.builder("/").initializer(sci).build())) {
            assertProtected(app, "/by-class");
            assertProtected(app, "/by-instance");
        }
    }

    @Test
    void setServletSecurityAndTheDescriptorStillWinOverTheInheritedConstraint() throws Exception {
        ServletContainerInitializer sci = (classes, ctx) -> {
            var open = ctx.addServlet("open", XmlSub.class);
            open.addMapping("/opened");
            open.setServletSecurity(new ServletSecurityElement(new HttpConstraintElement(TransportGuarantee.NONE)));
            ctx.addServlet("described", XmlSub.class).addMapping("/described");
        };
        var model = WebAppModel.builder("/").initializer(sci)
                .securityConstraints(List.of(constraint(List.of("/described"), List.of(), List.of(),
                        List.of("user"), null)))
                .securityRoles(List.of("admin", "user"))
                .build();
        try (var app = new SecureApp(model)) {
            assertEquals(200, app.get("/opened").statusCode());
            assertEquals(200, app.send("GET", "/described", "bob:b-secret").statusCode());
            assertEquals(403, app.send("GET", "/described", "alice:a-secret").statusCode());
        }
    }

    private static Object instance(ComponentFactory factory, Class<?> type) {
        try {
            return factory.newInstance(type);
        } catch (ServletException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Servlet runtimeSubclass() throws Throwable {
        var name = ClassDesc.of(InheritedServletSecurityEndToEndTest.class.getPackageName() + ".RuntimeServlet");
        var base = SecuredBase.class.describeConstable().orElseThrow();
        byte[] bytes = ClassFile.of().build(name, c -> c
                .withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER)
                .withSuperclass(base)
                .withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, code -> code
                        .aload(0)
                        .invokespecial(base, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                        .return_()));
        var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
        return (Servlet) lookup.findConstructor(lookup.lookupClass(),
                java.lang.invoke.MethodType.methodType(void.class)).asType(
                java.lang.invoke.MethodType.methodType(Object.class)).invoke();
    }
}
