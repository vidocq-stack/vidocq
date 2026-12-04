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

import java.lang.reflect.Method;
import java.util.Set;

/**
 * Applies JSR-250 authorization annotations on JAX-RS resource methods
 * (MicroProfile JWT 2.2 §1.1). For each method, registers a {@link RolesAllowedRequestFilter}
 * according to the effective annotation.
 *
 * <p>Precedence: annotations at <em>method</em> level override those at <em>class</em> level.
 * On a given target, order is {@code @DenyAll} &gt; {@code @RolesAllowed} &gt;
 * {@code @PermitAll}. A method with no effective annotation remains open (no filter).</p>
 *
 * <p>The method level is the resource method, or, when it carries none of the three annotations, the interface or
 * superclass method it implements or overrides (Jakarta REST 4.0 §3.6 lets the JAX-RS annotations live there): the
 * superclasses first, then the interfaces, the first declaration that carries one wins. The resource method is the
 * one the request runs, as {@link ResourceInfo#getResourceMethod()} names it (vidocq-security-scans#96).</p>
 */
@Provider
@ApplicationScoped
public class RolesAllowedDynamicFeature implements DynamicFeature {

    @Override
    public void configure(ResourceInfo resourceInfo, FeatureContext context) {
        Method method = securityAnnotated(resourceInfo.getResourceMethod());

        // Method level (takes precedence).
        if (method.isAnnotationPresent(DenyAll.class)) {
            context.register(RolesAllowedRequestFilter.denyAll());
            return;
        }
        RolesAllowed methodRoles = method.getAnnotation(RolesAllowed.class);
        if (methodRoles != null) {
            context.register(RolesAllowedRequestFilter.rolesAllowed(Set.of(methodRoles.value())));
            return;
        }
        if (method.isAnnotationPresent(PermitAll.class)) {
            return; // explicit @PermitAll: no constraint
        }

        // Fall back to class level.
        Class<?> resourceClass = resourceInfo.getResourceClass();
        if (resourceClass.isAnnotationPresent(DenyAll.class)) {
            context.register(RolesAllowedRequestFilter.denyAll());
            return;
        }
        RolesAllowed classRoles = resourceClass.getAnnotation(RolesAllowed.class);
        if (classRoles != null) {
            context.register(RolesAllowedRequestFilter.rolesAllowed(Set.of(classRoles.value())));
        }
        // Otherwise: no security annotation → open endpoint.
    }

    /**
     * {@code method} when it carries a security annotation, else the first method it overrides or implements that
     * does (superclasses, then interfaces at any depth), else {@code method}.
     */
    static Method securityAnnotated(Method method) {
        if (hasSecurityAnnotation(method)) return method;
        Class<?> owner = method.getDeclaringClass();
        for (Class<?> c = owner.getSuperclass(); c != null && c != Object.class; c = c.getSuperclass()) {
            Method declared = declaredIn(c, method);
            if (declared != null && hasSecurityAnnotation(declared)) return declared;
        }
        java.util.Deque<Class<?>> interfaces = new java.util.ArrayDeque<>();
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) interfaces.addAll(java.util.List.of(c.getInterfaces()));
        Set<Class<?>> seen = new java.util.HashSet<>();
        while (!interfaces.isEmpty()) {
            Class<?> iface = interfaces.poll();
            if (!seen.add(iface)) continue;
            Method declared = declaredIn(iface, method);
            if (declared != null && hasSecurityAnnotation(declared)) return declared;
            interfaces.addAll(java.util.List.of(iface.getInterfaces()));
        }
        return method;
    }

    private static boolean hasSecurityAnnotation(Method m) {
        return m.isAnnotationPresent(DenyAll.class) || m.isAnnotationPresent(RolesAllowed.class)
                || m.isAnnotationPresent(PermitAll.class);
    }

    private static Method declaredIn(Class<?> type, Method m) {
        try {
            return type.getDeclaredMethod(m.getName(), m.getParameterTypes());
        } catch (NoSuchMethodException _) {
            return null;
        }
    }
}
