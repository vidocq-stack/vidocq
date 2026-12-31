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

import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ResourceContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Configuration;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.Providers;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The constructor the stack makes a root resource or a provider with, when it makes them itself (Jakarta REST 4.0
 * §3.1.2, §4.1.3): of the public constructors whose every parameter it can supply, the one with the most parameters.
 * <ul>
 *   <li>A root resource constructor takes {@code @Context}, {@code @HeaderParam}, {@code @CookieParam},
 *       {@code @MatrixParam}, {@code @QueryParam} and {@code @PathParam} parameters, resolved for the request that
 *       makes the resource ({@link ParamExtractor#resolveConstructorArgs}).</li>
 *   <li>A provider constructor takes {@code @Context} parameters of the types of chapter 10 a provider may use, made
 *       once for the deployment: its {@code Application}, {@code Providers} and {@code Configuration}, and, for the
 *       request types, values that resolve the request being processed when a provider method uses them, since a
 *       provider is made before any request (§4.1.3, {@link ProviderContexts}).</li>
 * </ul>
 * The builder made both with their constructor without arguments alone: a resource got the wrong constructor, and a
 * provider without one stopped the build (BUG-20261218-04). A constructor without arguments that wins is left to the
 * caller, which prefers the generated adapter.
 */
final class InjectedConstructors {

    private static final System.Logger LOG = System.getLogger(InjectedConstructors.class.getName());

    /** §3.1.2: what a parameter of a root resource constructor may be annotated with. */
    private static final List<Class<? extends Annotation>> RESOURCE_SOURCES = List.of(Context.class,
            HeaderParam.class, CookieParam.class, MatrixParam.class, QueryParam.class, PathParam.class);

    /** §4.1.3, chapter 10: the {@code @Context} types of a provider constructor parameter. */
    private static final Set<Class<?>> PROVIDER_CONTEXTS = Set.of(Application.class, Providers.class,
            Configuration.class, HttpHeaders.class, UriInfo.class, Request.class, SecurityContext.class,
            ResourceInfo.class, ResourceContext.class);

    /** The constructor with parameters each resource class is made with, chosen once per class. */
    private static final ClassValue<Optional<Constructor<?>>> RESOURCES = new ClassValue<>() {
        @Override
        protected Optional<Constructor<?>> computeValue(Class<?> type) {
            return Optional.ofNullable(withParameters(widest(type, InjectedConstructors::resourceParameter)));
        }
    };

    private InjectedConstructors() {
    }

    /**
     * The widest public constructor of the root resource class {@code type} (§3.1.2), when it takes parameters; empty
     * when it is the one without arguments, or when no public constructor qualifies.
     */
    static Optional<Constructor<?>> resourceConstructor(Class<?> type) {
        return RESOURCES.get(type);
    }

    /**
     * The widest public constructor of the provider class {@code type} (§4.1.3), when it takes parameters; empty when
     * it is the one without arguments, or when no public constructor qualifies.
     */
    static Optional<Constructor<?>> providerConstructor(Class<?> type) {
        return Optional.ofNullable(withParameters(widest(type, InjectedConstructors::providerParameter)));
    }

    /** A resource made with {@code constructor}, its arguments those of the request being processed. */
    static Object newResource(Constructor<?> constructor) {
        return newInstance(constructor, ParamExtractor.resolveConstructorArgs(constructor.getParameters(),
                Invoker.currentMatch(), Invoker.currentRequest()));
    }

    /** A provider made with {@code constructor}, each argument the {@code @Context} value of its type. */
    static Object newProvider(Constructor<?> constructor, Function<Class<?>, Object> contexts) {
        Class<?>[] types = constructor.getParameterTypes();
        Object[] args = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            args[i] = contexts.apply(types[i]);
        }
        return newInstance(constructor, args);
    }

    private static boolean resourceParameter(Parameter parameter) {
        for (Class<? extends Annotation> source : RESOURCE_SOURCES) {
            if (parameter.isAnnotationPresent(source)) {
                return source != Context.class || ParamExtractor.suppliesContext(parameter.getType());
            }
        }
        return false;
    }

    private static boolean providerParameter(Parameter parameter) {
        return parameter.isAnnotationPresent(Context.class) && PROVIDER_CONTEXTS.contains(parameter.getType());
    }

    private static Constructor<?> withParameters(Constructor<?> constructor) {
        return constructor == null || constructor.getParameterCount() == 0 ? null : constructor;
    }

    /**
     * The public constructor of {@code type} with the most parameters, all of them {@code suppliable}; null without
     * one. Two of the same width are an ambiguity the specification leaves to the implementation: the first in the
     * order of their signatures wins, with a WARNING.
     */
    private static Constructor<?> widest(Class<?> type, Predicate<Parameter> suppliable) {
        List<Constructor<?>> candidates = new ArrayList<>();
        for (Constructor<?> constructor : type.getConstructors()) {
            if (Arrays.stream(constructor.getParameters()).allMatch(suppliable)) {
                candidates.add(constructor);
            }
        }
        if (candidates.isEmpty()) return null;
        candidates.sort(Comparator.<Constructor<?>>comparingInt(Constructor::getParameterCount).reversed()
                .thenComparing(Constructor::toGenericString));
        Constructor<?> widest = candidates.getFirst();
        if (candidates.size() > 1 && candidates.get(1).getParameterCount() == widest.getParameterCount()) {
            LOG.log(System.Logger.Level.WARNING, "{0} has several public constructors of {1} parameters Cassini can"
                    + " supply (Jakarta REST 4.0 §3.1.2, §4.1.3): it uses {2}",
                    type.getName(), widest.getParameterCount(), widest.toGenericString());
        }
        return widest;
    }

    private static Object newInstance(Constructor<?> constructor, Object[] args) {
        try {
            return constructor.newInstance(args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("The constructor " + constructor.toGenericString() + " failed",
                    e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to instantiate " + constructor.getDeclaringClass().getName(), e);
        }
    }
}
