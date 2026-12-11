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

import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.ext.Provider;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Applies the authorization annotations of Jakarta Annotations 2.1 ({@code @DenyAll}, {@code @RolesAllowed},
 * {@code @PermitAll}) to JAX-RS resource methods (MicroProfile JWT 2.2 §1.1): for each method, registers a
 * {@link RolesAllowedRequestFilter} according to the effective annotation, or nothing when the method is open.
 *
 * <p>The resource method is the one the request runs, as {@link ResourceInfo#getResourceMethod()} names it (Cassini
 * BUG-20261204-13). Its effective annotation:</p>
 * <ol>
 *   <li>The annotation on the method that runs, when it carries one: the method level beats the class level.</li>
 *   <li>Otherwise, every one of these counts, and the most restrictive wins, {@code @DenyAll} over
 *   {@code @RolesAllowed} over {@code @PermitAll}:
 *   <ul>
 *     <li>the class-level annotation of the class that declares the method that runs (Jakarta Annotations: a
 *     superclass's class-level annotation covers the methods it declares that a subclass inherits);</li>
 *     <li>the class-level annotation of the resource class, when the method is inherited: stricter than Jakarta
 *     Annotations, and what JAX-RS implementations read;</li>
 *     <li>for each superclass or interface that declares the method that runs overrides or implements (Jakarta
 *     REST 4.0 §3.6 lets the JAX-RS annotations live there), the annotation of that declaration, or, when it carries
 *     none, the class-level annotation of that type.</li>
 *   </ul>
 *   So an inherited {@code @PermitAll} never lifts a class-level {@code @RolesAllowed} or {@code @DenyAll}, nor does
 *   an inherited {@code @RolesAllowed} lift a class-level {@code @DenyAll}. Between two {@code @RolesAllowed}, a
 *   method-level one beats a class-level one, and otherwise the first in the order above.</li>
 * </ol>
 * <p>A method with no effective annotation stays open (no filter). A method whose annotations cannot be read is
 * refused to everyone: a dynamic feature that fails registers nothing, and the method would be open.</p>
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
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, () -> "The security annotations of " + describe(resourceInfo)
                    + " cannot be read; every call to it is refused (403)", e);
            constraint = Constraint.DENY;
        }
        switch (constraint.kind()) {
            case DENY_ALL -> context.register(RolesAllowedRequestFilter.denyAll());
            case ROLES_ALLOWED -> context.register(RolesAllowedRequestFilter.rolesAllowed(constraint.roles()));
            case PERMIT_ALL, NONE -> { /* open: no filter */ }
        }
    }

    /** The kinds of constraint, from the least to the most restrictive. */
    enum Kind { NONE, PERMIT_ALL, ROLES_ALLOWED, DENY_ALL }

    /**
     * An annotation read on a method or a type.
     *
     * @param methodLevel whether it was read on a method, which beats a class-level one of the same kind
     */
    record Constraint(Kind kind, Set<String> roles, boolean methodLevel) {
        static final Constraint NONE = new Constraint(Kind.NONE, Set.of(), false);
        static final Constraint DENY = new Constraint(Kind.DENY_ALL, Set.of(), true);
    }

    /** The effective constraint of {@code method} run on an instance of {@code resourceClass} (see the class doc). */
    static Constraint effectiveConstraint(Class<?> resourceClass, Method method) {
        Constraint onMethod = readOn(method, true);
        if (onMethod.kind() != Kind.NONE) return onMethod;
        Class<?> declaring = method.getDeclaringClass();
        Constraint chosen = readOn(declaring, false);
        Class<?> start = declaring;
        if (resourceClass != null && resourceClass != declaring && declaring.isAssignableFrom(resourceClass)) {
            chosen = stricter(chosen, readOn(resourceClass, false));
            start = resourceClass;
        }
        for (Class<?> type : supertypes(start)) {
            if (type != declaring) chosen = stricter(chosen, inheritedFrom(type, method));
        }
        return chosen;
    }

    /**
     * What {@code type} says of {@code method}: the annotation of the method of {@code type} that {@code method}
     * overrides or implements, else the class-level annotation of {@code type}; nothing when {@code type} declares no
     * such method.
     */
    private static Constraint inheritedFrom(Class<?> type, Method method) {
        Method declared = overridableIn(type, method);
        if (declared == null) return Constraint.NONE;
        Constraint site = readOn(declared, true);
        return site.kind() != Kind.NONE ? site : readOn(type, false);
    }

    /**
     * The more restrictive of the two; between two of the same kind, a method-level one beats a class-level one, and
     * otherwise {@code current}, read first.
     */
    private static Constraint stricter(Constraint current, Constraint candidate) {
        int byKind = candidate.kind().compareTo(current.kind());
        if (byKind != 0) return byKind > 0 ? candidate : current;
        return candidate.methodLevel() && !current.methodLevel() ? candidate : current;
    }

    private static Constraint readOn(AnnotatedElement element, boolean methodLevel) {
        if (element.isAnnotationPresent(DenyAll.class)) return new Constraint(Kind.DENY_ALL, Set.of(), methodLevel);
        RolesAllowed roles = element.getAnnotation(RolesAllowed.class);
        if (roles != null) {
            // Set.copyOf, not Set.of: a role named twice is no error (BUG-20261210-134).
            return new Constraint(Kind.ROLES_ALLOWED, Set.copyOf(Arrays.asList(roles.value())), methodLevel);
        }
        if (element.isAnnotationPresent(PermitAll.class)) return new Constraint(Kind.PERMIT_ALL, Set.of(), methodLevel);
        return Constraint.NONE;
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

    /** The method {@code type} declares with the name and parameters of {@code m} and that {@code m} can override. */
    private static Method overridableIn(Class<?> type, Method m) {
        try {
            Method declared = type.getDeclaredMethod(m.getName(), m.getParameterTypes());
            int modifiers = declared.getModifiers();
            return Modifier.isPrivate(modifiers) || Modifier.isStatic(modifiers) ? null : declared;
        } catch (NoSuchMethodException _) {
            return null;
        }
    }

    private static String describe(ResourceInfo resourceInfo) {
        try {
            Method m = resourceInfo.getResourceMethod();
            return m == null ? "a resource method of " + resourceInfo.getResourceClass() : m.toString();
        } catch (RuntimeException _) {
            return "a resource method";
        }
    }
}
