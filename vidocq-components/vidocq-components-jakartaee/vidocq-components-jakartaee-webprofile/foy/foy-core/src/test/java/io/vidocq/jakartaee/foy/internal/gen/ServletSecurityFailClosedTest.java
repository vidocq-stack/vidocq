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

import jakarta.servlet.Servlet;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.annotation.HttpConstraint;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.http.HttpServlet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where Foy cannot read a servlet's {@code @ServletSecurity} reliably, it keeps the constraint in force or refuses the
 * deployment, never serving the servlet unprotected without a word.
 */
class ServletSecurityFailClosedTest {

    @TempDir
    Path classes;

    /**
     * BUG-20261210-154: dev mode compiles in place, so the class file of a class from a directory may already be the
     * next version while the loaded class still runs. A {@code @ServletSecurity} removed on disk, or weakened, was
     * dropped while the class that declares it served; the loaded class's declaration now wins.
     */
    @Test
    void aConstraintRemovedOnDiskWhileItsClassRunsStaysInForce() throws Exception {
        var loader = new BytesLoader(getClass().getClassLoader(), classes.toUri().toURL());
        Class<?> removed = loader.define("gen.dev.Removed", securedClass("gen.dev.Removed", "admin"),
                plainClass("gen.dev.Removed", HttpServlet.class.getName()));
        Class<?> weakened = loader.define("gen.dev.Weakened", securedClass("gen.dev.Weakened", "admin"),
                securedClass("gen.dev.Weakened", "anyone"));
        Class<?> sub = loader.serve("gen.dev.Sub", plainClass("gen.dev.Sub", removed.getName()));

        assertEquals(List.of("admin"), roles(ClassFileDescriptorReader.read(removed).orElseThrow().servletSecurity()));
        assertEquals(List.of("admin"), roles(ClassFileDescriptorReader.read(weakened).orElseThrow().servletSecurity()));
        assertEquals(List.of("admin"), roles(ClassFileDescriptorReader.read(sub).orElseThrow().servletSecurity()),
                "through a subclass too");
        assertEquals(List.of("admin"), roles(WebComponentRegistry.forClassLoader(loader).lookup(removed)
                .descriptor().servletSecurity()));
    }

    /**
     * BUG-20261210-155: a servlet built on the application's own copy of the Servlet API is no servlet to Foy's
     * {@code jakarta.servlet} classes: its superclasses were not walked and its constraint was not read, without an
     * error. It is refused, with the reason.
     */
    @Test
    void aClassBuiltOnAnotherCopyOfTheServletApiIsRefused() throws Exception {
        URL api = Servlet.class.getProtectionDomain().getCodeSource().getLocation();
        // The bootstrap loader as parent: the platform loader would hand jakarta.servlet back to the module path's.
        try (var copy = new URLClassLoader(new URL[]{api}, null)) {
            Class<?> foreignServlet = copy.loadClass(HttpServlet.class.getName());
            assertNotSame(HttpServlet.class, foreignServlet, "the test needs a second copy of the Servlet API");
            var loader = new BytesLoader(copy, null);
            Class<?> sub = loader.serve("gen.copy.Sub", plainClass("gen.copy.Sub", HttpServlet.class.getName()));
            Class<?> secured = loader.serve("gen.copy.Secured", securedClass("gen.copy.Secured", "admin"));

            for (Class<?> type : List.of(sub, secured)) {
                var read = assertThrows(IllegalArgumentException.class, () -> ClassFileDescriptorReader.read(type));
                assertTrue(read.getMessage().contains(type.getName())
                        && read.getMessage().contains("copy of the Servlet API"), read::getMessage);
                var registry = WebComponentRegistry.forClassLoader(loader);
                var lookup = assertThrows(IllegalArgumentException.class, () -> registry.lookup(type));
                assertTrue(lookup.getMessage().contains("copy of the Servlet API"), lookup::getMessage);
            }
        }
    }

    /**
     * BUG-20261210-156: an image that serves no class files (a native image) may also have dropped the annotations of
     * a class: there, a servlet whose class bytes cannot be read and that no build-time record describes cannot be
     * told from one without a constraint, and is refused. On a JVM, annotations are always kept: nothing changes.
     */
    @Test
    void withoutClassBytesInAnImageThatMayDropAnnotationsAnUnrecordedServletIsRefused() throws Exception {
        String name = getClass().getPackageName() + ".ImageServlet";
        Class<?> hidden = MethodHandles.lookup()
                .defineHiddenClass(plainClass(name, HttpServlet.class.getName()), true).lookupClass();

        assertTrue(ClassFileDescriptorReader.read(hidden, false).isEmpty(), "on a JVM, as before");
        var e = assertThrows(IllegalArgumentException.class, () -> ClassFileDescriptorReader.read(hidden, true));
        assertTrue(e.getMessage().contains("foy-processor"), e::getMessage);
    }

    private static List<String> roles(ServletSecurityElement security) {
        assertNotNull(security, "no servlet security: the servlet would be deployed unprotected");
        return List.of(security.getRolesAllowed());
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

    /** A servlet extending {@code HttpServlet} by name, whose {@code @ServletSecurity} allows {@code role}. */
    private static byte[] securedClass(String name, String role) {
        String superclass = HttpServlet.class.getName();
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

    /**
     * Defines classes from bytes, from the code source {@code location} ({@code null} for none), and decides what
     * their {@code .class} resource answers.
     */
    private static final class BytesLoader extends ClassLoader {
        private final Map<String, byte[]> resources = new HashMap<>();
        private final ProtectionDomain domain;

        BytesLoader(ClassLoader parent, URL location) {
            super(parent);
            domain = location == null ? null
                    : new ProtectionDomain(new CodeSource(location, (Certificate[]) null), null, this, null);
        }

        Class<?> serve(String name, byte[] bytes) {
            return define(name, bytes, bytes);
        }

        Class<?> define(String name, byte[] bytes, byte[] resource) {
            resources.put(name.replace('.', '/') + ".class", resource);
            return defineClass(name, bytes, 0, bytes.length, domain);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            byte[] bytes = resources.get(name);
            return bytes != null ? new ByteArrayInputStream(bytes) : super.getResourceAsStream(name);
        }
    }
}
