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
package io.vidocq.cervantes.jaxrs;

import io.vidocq.cervantes.jaxrs.RolesAllowedDynamicFeature.Constraint;
import io.vidocq.cervantes.jaxrs.RolesAllowedDynamicFeature.Kind;
import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.AccessFlags;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The declarations a resource method overrides or implements in a type whose declared methods cannot all be linked,
 * read from the class file of that type (BUG-20261211-41).
 *
 * <p>{@code getDeclaredMethod} links every method a class declares: one that names a class missing at run time (a
 * method for an optional dependency) makes it throw a {@code NoClassDefFoundError}, whatever the method asked for. The
 * class file still says which methods the type declares and with which annotations, without loading any class.</p>
 *
 * <p>A declaration of the name and parameter descriptors of the method matches, and so does a generic one of the same
 * name and arity whose erased parameter types take those of the method: its type arguments are not followed here, and
 * a match only adds constraints. Without a class file to read (a native image, a generated class), what the type
 * declares is unknown, and reading fails: the method is refused to everyone.</p>
 */
final class ClassFileDeclarations {

    private static final String DENY_ALL = DenyAll.class.descriptorString();
    private static final String ROLES_ALLOWED = RolesAllowed.class.descriptorString();
    private static final String PERMIT_ALL = PermitAll.class.descriptorString();

    private static final System.Logger LOG = System.getLogger(ClassFileDeclarations.class.getName());

    private ClassFileDeclarations() {
    }

    /**
     * The security annotation of each method of {@code type} that {@code method} overrides or implements
     * ({@link Constraint#NONE} for one without).
     *
     * @param unlinkable what reflection threw on {@code type}
     * @throws IllegalStateException when the class file of {@code type} cannot be read
     */
    static List<Constraint> in(Class<?> type, Method method, LinkageError unlinkable) {
        ClassModel model = parse(type, unlinkable);
        List<Constraint> found = new ArrayList<>();
        for (MethodModel declared : model.methods()) {
            if (overriddenBy(declared, method, type.getClassLoader())) found.add(securityOf(declared));
        }
        LOG.log(System.Logger.Level.DEBUG, () -> "The methods of " + type.getName() + " cannot all be linked ("
                + unlinkable + "); its class file says what it declares for " + method);
        return found;
    }

    private static ClassModel parse(Class<?> type, LinkageError unlinkable) {
        // A class file is never encapsulated in a named module: any module can read it as a resource.
        try (InputStream in = type.getResourceAsStream('/' + type.getName().replace('.', '/') + ".class")) {
            if (in == null) throw unreadable(type, unlinkable);
            return ClassFile.of().parse(in.readAllBytes());
        } catch (IOException e) {
            IllegalStateException failure = unreadable(type, unlinkable);
            failure.addSuppressed(e);
            throw failure;
        }
    }

    private static IllegalStateException unreadable(Class<?> type, LinkageError unlinkable) {
        return new IllegalStateException("The methods of " + type.getName()
                + " cannot be linked, and its class file cannot be read", unlinkable);
    }

    private static boolean overriddenBy(MethodModel declared, Method method, ClassLoader loader) {
        AccessFlags flags = declared.flags();
        if (!declared.methodName().equalsString(method.getName())
                || flags.has(AccessFlag.PRIVATE) || flags.has(AccessFlag.STATIC)
                || flags.has(AccessFlag.BRIDGE) || flags.has(AccessFlag.SYNTHETIC)) {
            return false;
        }
        List<ClassDesc> parameters = declared.methodTypeSymbol().parameterList();
        Class<?>[] actual = method.getParameterTypes();
        if (parameters.size() != actual.length) return false;
        boolean generic = declared.findAttribute(Attributes.signature()).isPresent();
        boolean matches = true;
        for (int i = 0; i < actual.length && matches; i++) {
            matches = generic ? mayTake(parameters.get(i), actual[i], loader) : sameDescriptor(parameters.get(i), actual[i]);
        }
        return matches;
    }

    private static boolean sameDescriptor(ClassDesc parameter, Class<?> actual) {
        return parameter.descriptorString().equals(actual.descriptorString());
    }

    /**
     * Whether a generic parameter erased to {@code parameter} may take one of the class {@code actual}: its type
     * arguments are not followed here, so its erasure must take {@code actual} (BUG-20261211-46). A class that cannot
     * be loaded may: counting the declaration can only add a constraint.
     */
    private static boolean mayTake(ClassDesc parameter, Class<?> actual, ClassLoader loader) {
        if (sameDescriptor(parameter, actual)) return true;
        if (parameter.isPrimitive()) return false;
        String descriptor = parameter.descriptorString();
        String name = parameter.isArray() ? descriptor.replace('/', '.')
                : descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
        try {
            return Class.forName(name, false, loader).isAssignableFrom(actual);
        } catch (ClassNotFoundException | LinkageError _) {
            return true;
        }
    }

    /**
     * As {@link RolesAllowedDynamicFeature#readOn}: {@code @DenyAll}, else {@code @RolesAllowed},
     * else {@code @PermitAll}.
     */
    private static Constraint securityOf(MethodModel declared) {
        List<Annotation> annotations = declared.findAttribute(Attributes.runtimeVisibleAnnotations())
                .map(RuntimeVisibleAnnotationsAttribute::annotations).orElse(List.of());
        Constraint found = Constraint.NONE;
        for (Annotation annotation : annotations) {
            String descriptor = annotation.classSymbol().descriptorString();
            Constraint site = Constraint.NONE;
            if (DENY_ALL.equals(descriptor)) site = Constraint.DENY;
            else if (ROLES_ALLOWED.equals(descriptor)) site = rolesOf(annotation);
            else if (PERMIT_ALL.equals(descriptor)) site = Constraint.PERMIT;
            if (site.kind().compareTo(found.kind()) > 0) found = site;
        }
        return found;
    }

    private static Constraint rolesOf(Annotation rolesAllowed) {
        Set<String> roles = new LinkedHashSet<>();
        for (AnnotationElement element : rolesAllowed.elements()) {
            if (element.name().equalsString("value")) addRoles(element.value(), roles);
        }
        return new Constraint(Kind.ROLES_ALLOWED, List.of(Set.copyOf(roles)));
    }

    private static void addRoles(AnnotationValue value, Set<String> roles) {
        switch (value) {
            case AnnotationValue.OfArray array -> array.values().forEach(element -> addRoles(element, roles));
            case AnnotationValue.OfString role -> roles.add(role.stringValue());
            default -> throw new IllegalStateException("Unexpected @RolesAllowed value " + value);
        }
    }
}
