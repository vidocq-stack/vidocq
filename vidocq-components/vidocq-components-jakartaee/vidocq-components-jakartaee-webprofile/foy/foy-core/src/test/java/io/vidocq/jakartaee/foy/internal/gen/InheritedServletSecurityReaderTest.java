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

import io.vidocq.jakartaee.foy.internal.boot.ComponentFactory;
import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor;
import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor.Kind;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.annotation.HttpConstraint;
import jakarta.servlet.annotation.HttpMethodConstraint;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.annotation.ServletSecurity.EmptyRoleSemantic;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.invoke.MethodHandles;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** {@code @ServletSecurity} is {@code @Inherited} (Servlet 6.1 section 13.4.1). */
class InheritedServletSecurityReaderTest {

    @ServletSecurity(value = @HttpConstraint(rolesAllowed = "admin"),
            httpMethodConstraints = @HttpMethodConstraint(value = "POST", rolesAllowed = "writer"))
    public abstract static class SecuredBase extends HttpServlet {}

    public static class Inheriting extends SecuredBase {}

    public abstract static class Middle extends SecuredBase {}

    @ServletSecurity(@HttpConstraint(rolesAllowed = "user"))
    public static class Overriding extends Middle {}

    public static class BelowOverriding extends Overriding {}

    @ServletSecurity
    public static class OpenedAgain extends SecuredBase {}

    @WebServlet("/annotated-sub")
    public static class AnnotatedSub extends SecuredBase {}

    @ServletSecurity(@HttpConstraint(value = EmptyRoleSemantic.DENY, rolesAllowed = "admin"))
    public abstract static class MisusingBase extends HttpServlet {}

    public static class UnderMisusingBase extends MisusingBase {}

    @ServletSecurity(@HttpConstraint(rolesAllowed = "admin"))
    public static class SecuredHelper {}

    public static class HelperListener extends SecuredHelper implements ServletContextListener {}

    @ServletSecurity(@HttpConstraint(value = EmptyRoleSemantic.DENY, rolesAllowed = "admin"))
    public abstract static class MisusingFilterBase implements Filter {}

    public static class FilterUnderMisusingBase extends MisusingFilterBase {
        @Override public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain) {
            // never invoked
        }
    }

    @ServletSecurity(@HttpConstraint(rolesAllowed = "own"))
    public static class AnnotatedListener implements ServletContextListener {}

    @Test
    void onlyAServletInheritsTheConstraint() {
        assertNull(securityOf(HelperListener.class));
        assertNull(securityOf(FilterUnderMisusingBase.class), "a filter's superclass is not walked");
        assertEquals(List.of("own"), roles(securityOf(AnnotatedListener.class)), "the own annotation, as before");
    }

    private static ServletSecurityElement securityOf(Class<?> type) {
        return ClassFileDescriptorReader.read(type).orElseThrow().servletSecurity();
    }

    private static List<String> roles(ServletSecurityElement security) {
        assertNotNull(security, "no servlet security: the servlet would be deployed unprotected");
        return List.of(security.getRolesAllowed());
    }

    @Test
    void anUnannotatedSubclassInheritsTheConstraintOfItsAbstractBase() {
        var d = ClassFileDescriptorReader.read(Inheriting.class).orElseThrow();
        assertEquals(Kind.PLAIN, d.kind());
        assertEquals(List.of("admin"), roles(d.servletSecurity()));
        assertEquals(List.of("POST"), List.copyOf(d.servletSecurity().getMethodNames()));
    }

    @Test
    void anAnnotatedWebServletInheritsTheConstraintToo() {
        var d = ClassFileDescriptorReader.read(AnnotatedSub.class).orElseThrow();
        assertEquals(Kind.SERVLET, d.kind());
        assertEquals(List.of("admin"), roles(d.servletSecurity()));
    }

    @Test
    void theNearestDeclarationReplacesTheInheritedOneEntirely() {
        assertEquals(List.of("user"), roles(securityOf(Overriding.class)));
        assertTrue(securityOf(Overriding.class).getMethodNames().isEmpty(), "no merge with the base's methods");
        assertEquals(List.of("user"), roles(securityOf(BelowOverriding.class)));
        assertEquals(List.of(), roles(securityOf(OpenedAgain.class)));
        assertEquals(EmptyRoleSemantic.PERMIT, securityOf(OpenedAgain.class).getEmptyRoleSemantic());
        assertTrue(securityOf(OpenedAgain.class).getMethodNames().isEmpty());
    }

    @Test
    void theDefaultAndTheRegistryFactoriesSeeTheInheritedConstraint() {
        ClassLoader loader = getClass().getClassLoader();
        for (var factory : List.of(ComponentFactory.reflective(loader),
                RegistryComponentFactory.forClassLoader(loader))) {
            assertEquals(List.of("admin"), roles(factory.descriptor(Inheriting.class).servletSecurity()));
        }
    }

    @Test
    void aMisuseOnTheSuperclassFailsAndNamesIt() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> ClassFileDescriptorReader.read(UnderMisusingBase.class));
        assertTrue(e.getMessage().contains(MisusingBase.class.getName()), e.getMessage());
    }

    @Test
    void aSuperclassOfAnotherLoaderIsReadThroughItsOwnLoader() {
        var dependency = new BytesLoader(getClass().getClassLoader());
        dependency.serve("gen.dep.Base", securedClass("gen.dep.Base", HttpServlet.class.getName(), "admin"));
        var application = new BytesLoader(dependency);
        Class<?> sub = application.serve("gen.app.Sub", plainClass("gen.app.Sub", "gen.dep.Base"));
        assertEquals(List.of("admin"), roles(securityOf(sub)));
    }

    @Test
    void aSuperclassWithUnreachableBytesKeepsItsConstraint() {
        var loader = new BytesLoader(getClass().getClassLoader());
        loader.hide("gen.hidden.Base", securedClass("gen.hidden.Base", HttpServlet.class.getName(), "admin"));
        Class<?> sub = loader.serve("gen.hidden.Sub", plainClass("gen.hidden.Sub", "gen.hidden.Base"));
        assertEquals(List.of("admin"), roles(securityOf(sub)));
    }

    @Test
    void aSuperclassWithStaleBytesKeepsItsConstraint() {
        var loader = new BytesLoader(getClass().getClassLoader());
        loader.define("gen.stale.Base", securedClass("gen.stale.Base", HttpServlet.class.getName(), "admin"),
                plainClass("gen.stale.Other", HttpServlet.class.getName()));
        Class<?> sub = loader.serve("gen.stale.Sub", plainClass("gen.stale.Sub", "gen.stale.Base"));
        assertEquals(List.of("admin"), roles(securityOf(sub)));
    }

    @Test
    void aSubclassWithoutClassBytesInheritsTheConstraint() throws Exception {
        // Like a proxy or an intercepted subclass a container defines at runtime.
        String name = getClass().getPackageName() + ".RuntimeSubclass";
        Class<?> hidden = MethodHandles.lookup()
                .defineHiddenClass(plainClass(name, SecuredBase.class.getName()), true).lookupClass();
        assertTrue(ClassFileDescriptorReader.bytesOf(hidden).isEmpty());
        WebComponentDescriptor d = ComponentFactory.reflective(getClass().getClassLoader()).descriptor(hidden);
        assertEquals(List.of("admin"), roles(d.servletSecurity()));
        assertEquals(List.of("admin"),
                roles(RegistryComponentFactory.forClassLoader(getClass().getClassLoader())
                        .descriptor(hidden).servletSecurity()));
    }

    private static byte[] plainClass(String name, String superclass) {
        return ClassFile.of().build(ClassDesc.of(name), c -> c
                .withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER)
                .withSuperclass(ClassDesc.of(superclass))
                .withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, code -> code
                        .aload(0)
                        .invokespecial(ClassDesc.of(superclass), ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                        .return_()));
    }

    private static byte[] securedClass(String name, String superclass, String role) {
        var constraint = Annotation.of(HttpConstraint.class.describeConstable().orElseThrow(),
                AnnotationElement.of("rolesAllowed", AnnotationValue.ofArray(AnnotationValue.ofString(role))));
        var security = Annotation.of(ServletSecurity.class.describeConstable().orElseThrow(),
                AnnotationElement.of("value", AnnotationValue.ofAnnotation(constraint)));
        return ClassFile.of().build(ClassDesc.of(name), c -> c
                .withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER)
                .withSuperclass(ClassDesc.of(superclass))
                .with(RuntimeVisibleAnnotationsAttribute.of(security))
                .withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, code -> code
                        .aload(0)
                        .invokespecial(ClassDesc.of(superclass), ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                        .return_()));
    }

    /** Defines classes from bytes and decides what their {@code .class} resource answers. */
    private static final class BytesLoader extends ClassLoader {
        private final Map<String, byte[]> resources = new HashMap<>();

        BytesLoader(ClassLoader parent) {
            super(parent);
        }

        Class<?> serve(String name, byte[] bytes) {
            return define(name, bytes, bytes);
        }

        Class<?> hide(String name, byte[] bytes) {
            return define(name, bytes, null);
        }

        Class<?> define(String name, byte[] bytes, byte[] resource) {
            if (resource != null) {
                resources.put(name.replace('.', '/') + ".class", resource);
            }
            return defineClass(name, bytes, 0, bytes.length);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            byte[] bytes = resources.get(name);
            return bytes != null ? new ByteArrayInputStream(bytes) : super.getResourceAsStream(name);
        }
    }
}
