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
package io.vidocq.jakartaee.cassini.internal;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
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
 *                        (§6.5.2): a security annotation on it must not be ignored (BUG-20261204-13). On a route a
 *                        sub-resource locator leads to, the class of the object it returns decides it, at the request
 *                        ({@link #onInstanceOf}).
 * @param boundAlsoBy     the other classes and methods whose annotations bind this route's filters and that the
 *                        dynamic features see: on a route a sub-resource locator leads to, the classes between the
 *                        object it returned and the type it declares, that type included, with the method of each that
 *                        implements {@code javaMethod}. Empty on a route the scan made.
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
        Method implementationMethod,
        List<BindingSite> boundAlsoBy) {

    /** A resource class and its method that implements a resource method: where annotations that bind filters are. */
    public record BindingSite(Class<?> resourceClass, Method method) { }

    public ResourceMethod {
        boundAlsoBy = boundAlsoBy == null ? List.of() : List.copyOf(boundAlsoBy);
    }

    public ResourceMethod(Class<?> beanClass, Method javaMethod, String httpMethod,
                          UriTemplate template, Set<String> produces, Set<String> consumes,
                          Class<?> rootBeanClass, List<Method> locatorChain, int classPathLiterals,
                          boolean dynamicLocator, Method implementationMethod) {
        this(beanClass, javaMethod, httpMethod, template, produces, consumes, rootBeanClass, locatorChain,
                classPathLiterals, dynamicLocator, implementationMethod, List.of());
    }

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
        Method found = overrideIn(beanClass, annotated);
        // Only a bridge has the erased signature: the method it stands for is the one that implements the route.
        Method bridge = found == null ? bridgeIn(beanClass, annotated) : null;
        if (bridge != null) {
            Method target = bridgeTarget(beanClass, bridge);
            if (target != bridge) found = target;
        }
        // Read for its annotations only: the request still runs through javaMethod (adapter or virtual dispatch).
        return found == null ? annotated : found;
    }

    /** The bridge method of {@code beanClass} with the name and parameter types of {@code m}, or {@code null}. */
    private static Method bridgeIn(Class<?> beanClass, Method m) {
        for (Method candidate : beanClass.getMethods()) {
            if (candidate.isBridge() && candidate.getName().equals(m.getName())
                    && java.util.Arrays.equals(candidate.getParameterTypes(), m.getParameterTypes())) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * The method a bridge method of {@code beanClass} stands for: the typed override of a method declared with a type
     * variable, that is the method of the class with the same name whose parameter types are subtypes of the bridge's.
     * The bridge itself when none is found or when several overrides could be meant.
     */
    private static Method bridgeTarget(Class<?> beanClass, Method bridge) {
        Method typed = null;
        for (Method m : beanClass.getMethods()) {
            if (m.isBridge() || !m.getName().equals(bridge.getName())
                    || m.getParameterCount() != bridge.getParameterCount() || !narrows(m, bridge)) {
                continue;
            }
            if (typed != null) return bridge;
            typed = m;
        }
        return typed != null ? typed : bridge;
    }

    /** Whether each parameter type of {@code m} is the type of {@code bridge}'s, or a subtype of it. */
    private static boolean narrows(Method m, Method bridge) {
        Class<?>[] narrow = m.getParameterTypes();
        Class<?>[] wide = bridge.getParameterTypes();
        for (int i = 0; i < narrow.length; i++) {
            if (!wide[i].isAssignableFrom(narrow[i])) return false;
        }
        return true;
    }

    /**
     * §3.6, §6.5.5: this route on an object of {@code runtimeClass}, which a sub-resource locator returned: its
     * resource class is the class behind that object, a container's client proxy or intercepted subclass set aside
     * ({@link #classBehind}), and its implementation method the method of that class that implements or overrides
     * {@code javaMethod}. A locator declares a type, an interface or an abstract class often, and the scan saw only
     * that type: the annotations of the class the request runs, a security one among them, must count
     * (BUG-20261205-100). Those of the type the locator declares count still, and those of every class between the two,
     * the classes set aside included: the new route keeps them in {@link #boundAlsoBy}, so that it binds every filter
     * the former route bound. This route itself when nothing changes (the object is of its resource class, which no
     * container generated, and its implementation method is that class's), or when that class is no subtype of the
     * class that declares {@code javaMethod} (a client proxy that does not extend its bean class). A route scanned on
     * the class of a client proxy, which a locator returning {@code Object} gives, does change: its resource class
     * becomes the bean class, whose class-level {@code @RolesAllowed} or name binding must count (BUG-20261207-01).
     */
    public ResourceMethod onInstanceOf(Class<?> runtimeClass) {
        return onInstanceOf(runtimeClass, null);
    }

    /**
     * As {@link #onInstanceOf(Class)}, for an object whose class is a container's proxy that does not lead to its bean
     * class by its superclasses, which the bean provider names ({@code BeanProvider.beanClassOf}): {@code namedBeanClass}.
     * The route keeps its resource class, as the request runs on the proxy, and the bean class and its superclasses
     * join {@link #boundAlsoBy}: their annotations, a security one among them, bind the filters and are seen by the
     * dynamic features (§6.5.2, §6.5.5).
     *
     * @param namedBeanClass the bean class the bean provider names for {@code runtimeClass}, or {@code null}
     */
    public ResourceMethod onInstanceOf(Class<?> runtimeClass, Class<?> namedBeanClass) {
        ResourceMethod route = onInstanceOfClass(runtimeClass);
        return namedBeanClass == null ? route : route.alsoBoundBy(namedBeanClass);
    }

    /** This route, its annotations read also on {@code bean} and the classes it extends. */
    private ResourceMethod alsoBoundBy(Class<?> bean) {
        if (javaMethod == null) return this;
        Set<BindingSite> sites = new LinkedHashSet<>(boundAlsoBy);
        for (Class<?> c = bean; c != null && c != Object.class; c = c.getSuperclass()) {
            Method implementation = overrideIn(c, javaMethod);
            if (implementation != null && !(c == beanClass && implementation.equals(implementationMethod))) {
                sites.add(new BindingSite(c, implementation));
            }
        }
        if (sites.equals(new LinkedHashSet<>(boundAlsoBy))) return this;
        return new ResourceMethod(beanClass, javaMethod, httpMethod, template, produces, consumes, rootBeanClass,
                locatorChain, classPathLiterals, dynamicLocator, implementationMethod, new ArrayList<>(sites));
    }

    /** The public method of {@code c} with the name and parameter types of {@code m}, the most specific one, or null. */
    private static Method overrideIn(Class<?> c, Method m) {
        Method found = null;
        for (Method candidate : c.getMethods()) {
            if (!candidate.isBridge() && candidate.getName().equals(m.getName())
                    && java.util.Arrays.equals(candidate.getParameterTypes(), m.getParameterTypes())
                    && (found == null || found.getDeclaringClass().isAssignableFrom(candidate.getDeclaringClass()))) {
                found = candidate;
            }
        }
        return found;
    }

    private ResourceMethod onInstanceOfClass(Class<?> runtimeClass) {
        if (javaMethod == null || runtimeClass == null) return this;
        Class<?> behind = classBehind(runtimeClass);
        if (!javaMethod.getDeclaringClass().isAssignableFrom(behind)) return this;
        Method implementation = implementationOf(behind, javaMethod);
        if (runtimeClass == beanClass && behind == runtimeClass && implementation.equals(implementationMethod)) {
            return this;
        }
        Set<BindingSite> sites = new LinkedHashSet<>(boundAlsoBy);
        for (Class<?> c = runtimeClass; c != null && c != Object.class && beanClass.isAssignableFrom(c);
                c = c.getSuperclass()) {
            sites.add(new BindingSite(c, implementationOf(c, javaMethod)));
        }
        sites.add(new BindingSite(beanClass, implementationMethod));
        sites.remove(new BindingSite(behind, implementation));
        return new ResourceMethod(behind, javaMethod, httpMethod, template, produces, consumes, rootBeanClass,
                locatorChain, classPathLiterals, dynamicLocator, implementation, new ArrayList<>(sites));
    }

    /**
     * The class an object of {@code runtimeClass} stands for: {@code runtimeClass}, or the class above the classes a
     * CDI container generates around a bean, whose overrides carry no annotation. A Vauban client proxy, final and
     * named {@code <Bean>_ClientProxy}, an intercepted subclass {@code <Bean>$$Intercepted}, a Weld proxy or subclass
     * ({@code $$_Weld}), or a synthetic class. Cassini depends on no container: it reads their names.
     */
    static Class<?> classBehind(Class<?> runtimeClass) {
        Class<?> cur = runtimeClass;
        while (cur.getSuperclass() != null && cur.getSuperclass() != Object.class && generatedByAContainer(cur)) {
            cur = cur.getSuperclass();
        }
        return cur;
    }

    private static boolean generatedByAContainer(Class<?> c) {
        String name = c.getName();
        return c.isSynthetic()
                || (name.endsWith("_ClientProxy") && java.lang.reflect.Modifier.isFinal(c.getModifiers()))
                || name.contains("$$Intercepted")
                || name.contains("$$_Weld");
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
