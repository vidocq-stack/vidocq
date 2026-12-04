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
package io.vidocq.cassini.internal;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

/**
 * Model of a JAX-RS resource method discovered by Cassini.
 *
 * @param beanClass       class carrying the final method (sub-resource)
 * @param javaMethod      Java method carrying the JAX-RS annotations (already made accessible): the method of
 *                        {@code beanClass} itself, or the interface or superclass method it inherits them from
 *                        (§3.6) — null if dynamicLocator
 * @param httpMethod      HTTP verb (GET, POST, …)
 * @param template        combined URI template (class + method)
 * @param produces        media types declared via {@code @Produces}
 * @param consumes        media types declared via {@code @Consumes}
 * @param rootBeanClass   root class instantiated first (§3.4.1)
 * @param locatorChain    ordered chain of locator methods to invoke on the
 *                        root to reach the instance of {@code beanClass}
 * @param dynamicLocator  §3.4.1: catch-all route emitted when a sub-resource
 *                        locator returns {@code Object} or a non-scannable type.
 *                        At runtime, the Invoker executes the chain and scans the
 *                        effective class of the returned instance for dispatch.
 * @param implementationMethod the method of {@code beanClass} that the request runs: {@code javaMethod} itself, or
 *                        the method that implements or overrides it. What {@code ResourceInfo.getResourceMethod()}
 *                        names (§6.5.5), and whose annotations bind filters next to those of {@code javaMethod}
 *                        (§6.5.2): a security annotation on it must not be ignored (vidocq-security-scans#96).
 */
public record ResourceMethod(
        Class<?> beanClass,
        Method javaMethod,
        String httpMethod,
        UriTemplate template,
        Set<String> produces,
        Set<String> consumes,
        Class<?> rootBeanClass,
        List<Method> locatorChain,
        int classPathLiterals,
        boolean dynamicLocator,
        Method implementationMethod) {

    public ResourceMethod(Class<?> beanClass, Method javaMethod, String httpMethod,
                          UriTemplate template, Set<String> produces, Set<String> consumes,
                          Class<?> rootBeanClass, List<Method> locatorChain, int classPathLiterals,
                          boolean dynamicLocator) {
        this(beanClass, javaMethod, httpMethod, template, produces, consumes, rootBeanClass, locatorChain,
                classPathLiterals, dynamicLocator, implementationOf(beanClass, javaMethod));
    }

    /**
     * The method of {@code beanClass} that runs when {@code annotated} is invoked on an instance of it: the public
     * method of the same signature that {@code beanClass} declares or inherits, which overrides or implements
     * {@code annotated}. {@code annotated} itself when it is that method, when {@code beanClass} does not extend its
     * declaring class (a dynamic locator route), or when no such method is found.
     */
    static Method implementationOf(Class<?> beanClass, Method annotated) {
        if (annotated == null || beanClass == null || annotated.getDeclaringClass() == beanClass
                || !annotated.getDeclaringClass().isAssignableFrom(beanClass)) {
            return annotated;
        }
        Method found = null;
        for (Method m : beanClass.getMethods()) {
            if (!m.isBridge() && m.getName().equals(annotated.getName())
                    && java.util.Arrays.equals(m.getParameterTypes(), annotated.getParameterTypes())
                    && (found == null || found.getDeclaringClass().isAssignableFrom(m.getDeclaringClass()))) {
                found = m;
            }
        }
        // Read for its annotations only: the request still runs through javaMethod (adapter or virtual dispatch).
        return found == null ? annotated : found;
    }

    public ResourceMethod(Class<?> beanClass, Method javaMethod, String httpMethod,
                          UriTemplate template, Set<String> produces, Set<String> consumes,
                          Class<?> rootBeanClass, List<Method> locatorChain, int classPathLiterals) {
        this(beanClass, javaMethod, httpMethod, template, produces, consumes,
                rootBeanClass, locatorChain, classPathLiterals, false);
    }

    public ResourceMethod(Class<?> beanClass, Method javaMethod, String httpMethod,
                          UriTemplate template, Set<String> produces, Set<String> consumes) {
        this(beanClass, javaMethod, httpMethod, template, produces, consumes, null, null, 0, false);
    }

    /** Compatibilité : locator unique (chaîne de longueur 1). */
    public ResourceMethod(Class<?> beanClass, Method javaMethod, String httpMethod,
                          UriTemplate template, Set<String> produces, Set<String> consumes,
                          Class<?> rootBeanClass, Method locator) {
        this(beanClass, javaMethod, httpMethod, template, produces, consumes, rootBeanClass,
                locator == null ? null : List.of(locator), 0, false);
    }

    public String path() {
        return template.template();
    }

    /** True if this route comes from a sub-resource locator §3.4.1. */
    public boolean isLocated() {
        return locatorChain != null && !locatorChain.isEmpty() && rootBeanClass != null;
    }
}
