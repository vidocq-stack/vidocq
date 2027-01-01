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

import io.vidocq.jakartaee.cassini.spi.security.LocatorGuard;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;

import java.lang.annotation.AnnotationFormatError;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Enforces {@code @RolesAllowed}, {@code @DenyAll} and {@code @PermitAll} on a sub-resource locator before Cassini runs
 * it, with the rules {@link RolesAllowedDynamicFeature} applies to a resource method: the annotation of the locator, else
 * that of the class it runs on (the root resource class for the first locator of a chain). A caller with no token gets
 * the {@code 401} of the method filter, one without the role its {@code 403}. Cassini ran the locators, and created the
 * root resource, for any caller, and checked only the final method: a class-level {@code @RolesAllowed} on a root
 * resource did not cover the sub-resources its locators lead to (vidocq-security-scans#344, F201; maintainer decision:
 * check at the locator, as interceptor-based servers do).
 *
 * <p>A Cassini service ({@code provides} in {@code module-info}, {@code META-INF/services} on the class path), no bean:
 * another Jakarta REST implementation never loads it, and {@code cassini-api} stays a compile-time dependency.</p>
 */
public final class CervantesLocatorGuard implements LocatorGuard {

    private static final System.Logger LOG = System.getLogger(CervantesLocatorGuard.class.getName());

    /** The check of each locator, by the class it runs on: read once, as the method filter is registered once. */
    private static final ClassValue<Map<Method, Optional<RolesAllowedRequestFilter>>> CHECKS = new ClassValue<>() {
        @Override
        protected Map<Method, Optional<RolesAllowedRequestFilter>> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    @Override
    public void beforeLocator(Class<?> runtimeClass, Method declaration, SecurityContext securityContext) {
        // The class the object stands for, past the classes a container generates around a bean, and the method that
        // runs on it: Cassini hands the declaration that carries the JAX-RS annotations, an interface or superclass
        // method when the class overrides the locator without them, and the security rules read the override
        // and its class, as they do for a resource method.
        Class<?> resourceClass = classBehind(runtimeClass);
        Method locator = implementationOf(resourceClass, declaration);
        Optional<RolesAllowedRequestFilter> check = CHECKS.get(resourceClass)
                .computeIfAbsent(locator, method -> checkOf(resourceClass, method));
        if (check.isEmpty()) return;
        Response refusal = check.get().refusal(securityContext);
        if (refusal != null) throw new WebApplicationException(refusal);
    }

    /**
     * {@code runtimeClass}, or the class above the classes a CDI container generates around a bean, which carry no
     * annotation: a client proxy named {@code <Bean>_ClientProxy}, an intercepted subclass {@code <Bean>$$Intercepted},
     * a Weld proxy, a synthetic class. Found by name, as Cassini does for a resource method: the guard depends on no
     * container.
     */
    static Class<?> classBehind(Class<?> runtimeClass) {
        Class<?> type = runtimeClass;
        while (type.getSuperclass() != null && type.getSuperclass() != Object.class && generatedByAContainer(type)) {
            type = type.getSuperclass();
        }
        return type;
    }

    private static boolean generatedByAContainer(Class<?> type) {
        String name = type.getName();
        return type.isSynthetic()
                || (name.endsWith("_ClientProxy") && Modifier.isFinal(type.getModifiers()))
                || name.contains("$$Intercepted")
                || name.contains("$$_Weld");
    }

    /**
     * The method of {@code type} that runs when {@code declaration} is called on one of its objects: the most specific
     * non-bridge method of the hierarchy with the same name and parameter types (or, under a generic declaration, of
     * parameter types that fit), else {@code declaration} itself (an interface default method).
     */
    static Method implementationOf(Class<?> type, Method declaration) {
        if (Modifier.isStatic(declaration.getModifiers())) return declaration;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method candidate : c.getDeclaredMethods()) {
                if (!candidate.isBridge() && !candidate.isSynthetic() && !Modifier.isStatic(candidate.getModifiers())
                        && candidate.getName().equals(declaration.getName())
                        && fits(candidate.getParameterTypes(), declaration.getParameterTypes())) {
                    return candidate;
                }
            }
        }
        return declaration;
    }

    private static boolean fits(Class<?>[] implementation, Class<?>[] declaration) {
        if (implementation.length != declaration.length) return false;
        for (int i = 0; i < implementation.length; i++) {
            if (!declaration[i].isAssignableFrom(implementation[i])) return false;
        }
        return true;
    }

    /** The filter of the constraint that applies to {@code locator} run on {@code resourceClass}; empty when open. */
    private static Optional<RolesAllowedRequestFilter> checkOf(Class<?> resourceClass, Method locator) {
        RolesAllowedDynamicFeature.Constraint constraint;
        try {
            constraint = RolesAllowedDynamicFeature.effectiveConstraint(resourceClass, locator);
        } catch (RuntimeException | LinkageError | AnnotationFormatError e) {
            LOG.log(System.Logger.Level.ERROR, () -> "The security annotations of the sub-resource locator "
                    + resourceClass.getName() + "#" + locator.getName() + " cannot be read; every call is refused (403)", e);
            constraint = RolesAllowedDynamicFeature.Constraint.DENY;
        }
        return switch (constraint.kind()) {
            case DENY_ALL -> Optional.of(RolesAllowedRequestFilter.denyAll());
            case ROLES_ALLOWED -> Optional.of(RolesAllowedRequestFilter.rolesAllowedEach(constraint.roleSets()));
            case PERMIT_ALL, NONE -> Optional.empty();
        };
    }
}
