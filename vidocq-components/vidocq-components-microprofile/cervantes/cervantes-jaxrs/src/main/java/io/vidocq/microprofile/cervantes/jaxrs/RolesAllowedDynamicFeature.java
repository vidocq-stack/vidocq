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
package io.vidocq.microprofile.cervantes.jaxrs;

import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.ext.Provider;

import java.lang.annotation.AnnotationFormatError;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Applies the authorization annotations of Jakarta Annotations 2.1 ({@code @DenyAll}, {@code @RolesAllowed},
 * {@code @PermitAll}) to JAX-RS resource methods (MicroProfile JWT 2.2 §1.1): for each method, registers one
 * {@link RolesAllowedRequestFilter} according to the effective annotations, or nothing when the method is open.
 *
 * <p>The resource method is the one the request runs, as {@link ResourceInfo#getResourceMethod()} names it (Cassini
 * BUG-20261204-13). Its effective annotations:</p>
 * <ol>
 *   <li>The annotation on the method that runs, when it carries one: the method level beats the class level.</li>
 *   <li>Otherwise, every one of these applies:
 *   <ul>
 *     <li>the class-level annotation of the class that declares the method that runs (Jakarta Annotations: a
 *     superclass's class-level annotation covers the methods it declares that a subclass inherits);</li>
 *     <li>the class-level annotation of the resource class, when the method is inherited: stricter than Jakarta
 *     Annotations, and what JAX-RS implementations read;</li>
 *     <li>for each superclass or interface that declares a method the method that runs overrides or implements
 *     (Jakarta REST 4.0 §3.6 lets the JAX-RS annotations live there), the annotation of that declaration, or, when it
 *     carries none, the class-level annotation of that type. A generic declaration counts with the type arguments the
 *     resource class gives it: {@code create(String)} implements {@code create(T)} of {@code Repository<String>}
 *     ({@link OverriddenDeclarations}).</li>
 *   </ul>
 *   A {@code @DenyAll} among them refuses every caller; otherwise the caller needs a role of each
 *   {@code @RolesAllowed} among them; a {@code @PermitAll} lifts none of them.</li>
 * </ol>
 * <p>So the result is never looser than Jakarta Annotations, nor than the method-then-resource-class reading of
 * earlier releases. A method with no effective annotation stays open (no filter). A supertype whose declared methods
 * cannot all be linked (one names a class missing at run time) is read from its class file
 * ({@link ClassFileDeclarations}). A method whose annotations cannot be read otherwise (a {@code RuntimeException}, a
 * {@code LinkageError}, an {@code AnnotationFormatError}) is refused to everyone: a dynamic feature that fails
 * registers nothing, and the method would be open.</p>
 */
@Provider
@ApplicationScoped
public class RolesAllowedDynamicFeature implements DynamicFeature {

    private static final System.Logger LOG = System.getLogger(RolesAllowedDynamicFeature.class.getName());

    @Override
    public void configure(ResourceInfo resourceInfo, FeatureContext context) {
        Constraint constraint;
        try {
            constraint = effectiveConstraint(resourceInfo.getResourceClass(), resourceInfo.getResourceMethod());
        } catch (RuntimeException | LinkageError | AnnotationFormatError e) {
            // AnnotationFormatError is an Error but no LinkageError: a malformed annotation (BUG-20261211-43).
            LOG.log(System.Logger.Level.ERROR, () -> "The security annotations of " + describe(resourceInfo)
                    + " cannot be read; every call to it is refused (403)", e);
            constraint = Constraint.DENY;
        }
        switch (constraint.kind()) {
            case DENY_ALL -> context.register(RolesAllowedRequestFilter.denyAll());
            case ROLES_ALLOWED -> context.register(RolesAllowedRequestFilter.rolesAllowedEach(constraint.roleSets()));
            case PERMIT_ALL, NONE -> { /* open: no filter */ }
        }
    }

    /** The kinds of constraint, from the least to the most restrictive. */
    enum Kind { NONE, PERMIT_ALL, ROLES_ALLOWED, DENY_ALL }

    /**
     * What applies to a method.
     *
     * @param roleSets for {@link Kind#ROLES_ALLOWED}, the sets of roles the caller needs a role of each of
     */
    record Constraint(Kind kind, List<Set<String>> roleSets) {
        static final Constraint NONE = new Constraint(Kind.NONE, List.of());
        static final Constraint PERMIT = new Constraint(Kind.PERMIT_ALL, List.of());
        static final Constraint DENY = new Constraint(Kind.DENY_ALL, List.of());

        /** This constraint and {@code other} both: a {@code @DenyAll} wins, and every set of roles is required. */
        Constraint and(Constraint other) {
            if (kind == Kind.DENY_ALL || other.kind == Kind.DENY_ALL) return DENY;
            if (kind != Kind.ROLES_ALLOWED || other.kind != Kind.ROLES_ALLOWED) {
                return kind.compareTo(other.kind) >= 0 ? this : other;
            }
            Set<Set<String>> all = new LinkedHashSet<>(roleSets);
            all.addAll(other.roleSets);
            return new Constraint(Kind.ROLES_ALLOWED, List.copyOf(all));
        }
    }

    /** The effective constraint of {@code method} run on an instance of {@code resourceClass} (see the class doc). */
    static Constraint effectiveConstraint(Class<?> resourceClass, Method method) {
        Constraint onMethod = readOn(method);
        if (onMethod.kind() != Kind.NONE) return onMethod;
        Class<?> declaring = method.getDeclaringClass();
        Constraint all = readOn(declaring);
        Class<?> start = declaring;
        if (resourceClass != null && resourceClass != declaring && declaring.isAssignableFrom(resourceClass)) {
            all = all.and(readOn(resourceClass));
            start = resourceClass;
        }
        OverriddenDeclarations overridden = new OverriddenDeclarations(start);
        for (Class<?> type : supertypes(start)) {
            if (type != declaring) all = all.and(inheritedFrom(type, method, overridden));
        }
        return all;
    }

    /**
     * What {@code type} says of {@code method}: for each method of {@code type} that {@code method} overrides or
     * implements, its annotation, else the class-level annotation of {@code type}; nothing when {@code type} declares
     * no such method.
     */
    private static Constraint inheritedFrom(Class<?> type, Method method, OverriddenDeclarations overridden) {
        Constraint all = Constraint.NONE;
        for (Constraint site : overridden.in(type, method)) {
            all = all.and(site.kind() != Kind.NONE ? site : readOn(type));
        }
        return all;
    }

    /** The security annotation {@code element} carries, the strictest first. */
    static Constraint readOn(AnnotatedElement element) {
        if (element.isAnnotationPresent(DenyAll.class)) return Constraint.DENY;
        RolesAllowed roles = element.getAnnotation(RolesAllowed.class);
        if (roles != null) {
            // Set.copyOf, not Set.of: a role named twice is no error (BUG-20261210-134).
            return new Constraint(Kind.ROLES_ALLOWED, List.of(Set.copyOf(Arrays.asList(roles.value()))));
        }
        return element.isAnnotationPresent(PermitAll.class) ? Constraint.PERMIT : Constraint.NONE;
    }

    /**
     * The superclasses of {@code start} (itself included), nearest first, then the interfaces they implement, at any
     * depth, breadth first.
     */
    private static List<Class<?>> supertypes(Class<?> start) {
        Set<Class<?>> types = new LinkedHashSet<>();
        Deque<Class<?>> interfaces = new ArrayDeque<>();
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            types.add(c);
            interfaces.addAll(List.of(c.getInterfaces()));
        }
        while (!interfaces.isEmpty()) {
            Class<?> iface = interfaces.poll();
            if (types.add(iface)) interfaces.addAll(List.of(iface.getInterfaces()));
        }
        return new ArrayList<>(types);
    }

    private static String describe(ResourceInfo resourceInfo) {
        try {
            Method m = resourceInfo.getResourceMethod();
            return m == null ? "a resource method of " + resourceInfo.getResourceClass() : m.toString();
        } catch (RuntimeException | LinkageError | AnnotationFormatError _) {
            return "a resource method";
        }
    }
}
