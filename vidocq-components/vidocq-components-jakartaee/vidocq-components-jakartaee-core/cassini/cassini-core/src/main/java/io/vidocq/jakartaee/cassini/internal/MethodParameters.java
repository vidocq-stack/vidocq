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

import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.Suspended;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.sse.SseEventSink;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The parameters of a resource method, or of a sub-resource locator, as resolving them on a
 * request needs them (§3.2): where each value comes from, under which name, with which default.
 *
 * <p>Read once per method. The JDK takes a lock on every {@code Parameter.getAnnotation} and
 * parses the annotations of every parameter of the method again on every
 * {@code Parameter.getAnnotations()}: resolving the arguments from them cost a dozen of the
 * first and up to two of the second per parameter and per request.</p>
 *
 * <p>The cache hangs off the declaring class through a {@link ClassValue}: it goes away with
 * the class, when an application is undeployed.</p>
 */
final class MethodParameters {

    /** Where the value of a parameter comes from (§3.2, §8.2, §9.2), by order of precedence. */
    enum Source { CONTEXT, SUSPENDED, BEAN, PATH, QUERY, HEADER, COOKIE, FORM, MATRIX, ENTITY, NONE }

    private static final ClassValue<Map<Executable, MethodParameters>> BY_CLASS = new ClassValue<>() {
        @Override
        protected Map<Executable, MethodParameters> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    /** The parameters of a method whose types use type variables, by resource class: the class binds them. */
    private static final ClassValue<Map<Executable, MethodParameters>> BY_RESOURCE_CLASS = new ClassValue<>() {
        @Override
        protected Map<Executable, MethodParameters> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    private final Param[] params;
    private final int suspended;
    private final int sseSink;
    private final boolean encoded;
    private final java.lang.annotation.Annotation[] annotations;
    private final java.lang.reflect.Type genericReturnType;
    /** Whether a parameter or the return type uses a type variable, which a resource class may bind. */
    private final boolean typeVariables;

    private MethodParameters(Executable executable, Map<TypeVariable<?>, Type> bindings) {
        encoded = executable.isAnnotationPresent(jakarta.ws.rs.Encoded.class);
        annotations = executable.getAnnotations();
        Type returned = executable instanceof java.lang.reflect.Method m ? m.getGenericReturnType() : null;
        genericReturnType = returned == null ? null : resolve(returned, bindings);
        boolean variables = returned != null && hasTypeVariable(returned);
        Parameter[] declared = executable.getParameters();
        params = new Param[declared.length];
        int suspendedAt = -1;
        int sseSinkAt = -1;
        for (int i = 0; i < declared.length; i++) {
            variables |= hasTypeVariable(declared[i].getParameterizedType());
            Param p = new Param(declared[i], bindings);
            params[i] = p;
            if (suspendedAt < 0 && p.source == Source.SUSPENDED && AsyncResponse.class.isAssignableFrom(p.type)) {
                suspendedAt = i;
            }
            if (sseSinkAt < 0 && p.type == SseEventSink.class) sseSinkAt = i;
        }
        suspended = suspendedAt;
        sseSink = sseSinkAt;
        typeVariables = variables;
    }

    /** The parameters of {@code executable}, read on the first call and shared afterwards. */
    static MethodParameters of(Executable executable) {
        return BY_CLASS.get(executable.getDeclaringClass())
                .computeIfAbsent(executable, e -> new MethodParameters(e, Map.of()));
    }

    /**
     * The parameters of {@code executable} as a resource method of {@code resourceClass}: a type variable of a generic
     * class or interface it inherits the method from ({@code GenBase<T>}) takes the type {@code resourceClass} binds
     * it to ({@code extends GenBase<String>}), for the parameters and the return type. Read as {@code Object}, such a
     * parameter made every route of the method a 404, its entity a 415 (vidocq-security-scans#181). A method without
     * a type variable is shared by every resource class, as {@link #of(Executable)} gives it.
     */
    static MethodParameters of(Executable executable, Class<?> resourceClass) {
        MethodParameters declared = of(executable);
        if (!declared.typeVariables || resourceClass == null || resourceClass == executable.getDeclaringClass()) {
            return declared;
        }
        return BY_RESOURCE_CLASS.get(resourceClass)
                .computeIfAbsent(executable, e -> new MethodParameters(e, bindings(resourceClass)));
    }

    /** The type each type variable of the classes and interfaces above {@code type} is bound to, through it. */
    private static Map<TypeVariable<?>, Type> bindings(Class<?> type) {
        Map<TypeVariable<?>, Type> out = new HashMap<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            bind(c.getGenericSuperclass(), out);
            for (Type implemented : c.getGenericInterfaces()) bindInterface(implemented, out);
        }
        return out;
    }

    private static void bindInterface(Type implemented, Map<TypeVariable<?>, Type> out) {
        bind(implemented, out);
        Class<?> raw = Param.rawOf(implemented, null);
        if (raw == null) return;
        for (Type above : raw.getGenericInterfaces()) bindInterface(above, out);
    }

    /** Binds the type variables of the class {@code supertype} parameterizes to its type arguments. */
    private static void bind(Type supertype, Map<TypeVariable<?>, Type> out) {
        if (!(supertype instanceof ParameterizedType p) || !(p.getRawType() instanceof Class<?> raw)) return;
        TypeVariable<?>[] variables = raw.getTypeParameters();
        Type[] arguments = p.getActualTypeArguments();
        for (int i = 0; i < variables.length && i < arguments.length; i++) out.putIfAbsent(variables[i], arguments[i]);
    }

    /** {@code type} with the type variables {@code bindings} binds replaced, through the variables they bind to. */
    static Type resolve(Type type, Map<TypeVariable<?>, Type> bindings) {
        if (bindings.isEmpty()) return type;
        if (type instanceof TypeVariable<?> variable) {
            Type bound = variable;
            for (int hops = 0; bound instanceof TypeVariable<?> v && bindings.containsKey(v) && hops < 32; hops++) {
                bound = bindings.get(v);
            }
            return bound;
        }
        if (type instanceof ParameterizedType p && hasTypeVariable(p)) {
            Type[] arguments = p.getActualTypeArguments().clone();
            for (int i = 0; i < arguments.length; i++) arguments[i] = resolve(arguments[i], bindings);
            return new ResolvedType((Class<?>) p.getRawType(), arguments, p.getOwnerType());
        }
        return type;
    }

    private static boolean hasTypeVariable(Type type) {
        if (type instanceof TypeVariable<?>) return true;
        if (type instanceof ParameterizedType p) {
            for (Type argument : p.getActualTypeArguments()) {
                if (hasTypeVariable(argument)) return true;
            }
        }
        return false;
    }

    /** A parameterized type whose type arguments a resource class bound; equal to the JDK's for the same type. */
    @SuppressWarnings("ArrayRecordComponent") // equals and hashCode are written below, over the array
    private record ResolvedType(Class<?> raw, Type[] arguments, Type owner) implements ParameterizedType {
        @Override public Type[] getActualTypeArguments() { return arguments.clone(); }
        @Override public Type getRawType() { return raw; }
        @Override public Type getOwnerType() { return owner; }

        @Override public boolean equals(Object other) {
            return other instanceof ParameterizedType p && raw.equals(p.getRawType())
                    && java.util.Objects.equals(owner, p.getOwnerType())
                    && java.util.Arrays.equals(arguments, p.getActualTypeArguments());
        }

        @Override public int hashCode() {
            return java.util.Arrays.hashCode(arguments) ^ java.util.Objects.hashCode(owner) ^ raw.hashCode();
        }

        @Override public String toString() {
            return raw.getName() + java.util.Arrays.stream(arguments).map(Type::getTypeName)
                    .collect(java.util.stream.Collectors.joining(", ", "<", ">"));
        }
    }

    int size() {
        return params.length;
    }

    Param get(int index) {
        return params[index];
    }

    /** The index of the first {@code @Suspended AsyncResponse} parameter (§8.2), or -1. */
    int suspended() {
        return suspended;
    }

    /** The index of the first {@code SseEventSink} parameter (§9.5), or -1. */
    int sseSink() {
        return sseSink;
    }

    /** Whether the executable is annotated {@code @Encoded} (§3.2), read once (BUG-20261102-01). */
    boolean encoded() {
        return encoded;
    }

    /**
     * The annotations of the executable, read once and shared (BUG-20261102-01): {@code getAnnotations()} copies
     * its array at every call. Callers must not modify it.
     */
    java.lang.annotation.Annotation[] annotations() {
        return annotations;
    }

    /** The generic return type of a method, read once (BUG-20261102-01); {@code null} for a constructor. */
    java.lang.reflect.Type genericReturnType() {
        return genericReturnType;
    }

    /** One parameter: its type, its annotations, and what they say about its value. */
    static final class Param {
        private final Parameter parameter;
        private final Class<?> type;
        private final Type genericType;
        private final Class<?> element;
        private final Annotation[] annotations;
        private final Source source;
        private final String name;
        private final String defaultValue;
        private final boolean encoded;

        private Param(Parameter parameter, Map<TypeVariable<?>, Type> bindings) {
            this.parameter = parameter;
            this.genericType = resolve(parameter.getParameterizedType(), bindings);
            this.type = rawOf(genericType, parameter.getType());
            this.element = ParamValueConverter.isListLike(type) ? elementOf(genericType) : type;
            this.annotations = parameter.getAnnotations();
            Annotation from = null;
            Source chosen = null;
            String defaulted = null;
            boolean encodedHere = false;
            boolean anyJaxRs = false;
            for (Annotation a : annotations) {
                Source s = sourceOf(a);
                if (s != null && (chosen == null || s.compareTo(chosen) < 0)) {
                    chosen = s;
                    from = a;
                }
                if (a instanceof DefaultValue d) defaulted = d.value();
                if (a instanceof Encoded) encodedHere = true;
                anyJaxRs |= a.annotationType().getName().startsWith("jakarta.ws.rs.");
            }
            if (chosen == null) chosen = anyJaxRs ? Source.NONE : Source.ENTITY;
            this.source = chosen;
            this.name = nameOf(from);
            this.defaultValue = defaulted;
            this.encoded = encodedHere;
        }

        /** The reflective parameter, for its name in error messages. */
        Parameter parameter() {
            return parameter;
        }

        Class<?> type() {
            return type;
        }

        Type genericType() {
            return genericType;
        }

        /** The element type of a {@code List}, {@code Set}, {@code SortedSet} or {@code Collection}
         *  parameter ({@code String} when it is not a class), the type itself otherwise. */
        Class<?> element() {
            return element;
        }

        /** The annotations of the parameter, shared: providers receive them read-only (§4.2.1). */
        Annotation[] annotations() {
            return annotations;
        }

        Source source() {
            return source;
        }

        /** The name given to the source annotation ({@code @PathParam("id")} → {@code id}), or null. */
        String name() {
            return name;
        }

        /** The value of {@code @DefaultValue}, or null. */
        String defaultValue() {
            return defaultValue;
        }

        /** True when the parameter itself carries {@code @Encoded}. */
        boolean encoded() {
            return encoded;
        }

        /** True when a {@code @PathParam} wants the raw segments, matrix parameters included. */
        boolean wantsPathSegments() {
            return PathSegment.class.isAssignableFrom(type);
        }

        /** §3.2: a value that cannot be converted is a 404 for a path, matrix or query parameter,
         *  a 400 otherwise. */
        boolean notFoundWhenInvalid() {
            return source == Source.PATH || source == Source.MATRIX || source == Source.QUERY;
        }

        private static Source sourceOf(Annotation a) {
            return switch (a) {
                case Context _ -> Source.CONTEXT;
                case Suspended _ -> Source.SUSPENDED;
                case BeanParam _ -> Source.BEAN;
                case PathParam _ -> Source.PATH;
                case QueryParam _ -> Source.QUERY;
                case HeaderParam _ -> Source.HEADER;
                case CookieParam _ -> Source.COOKIE;
                case FormParam _ -> Source.FORM;
                case MatrixParam _ -> Source.MATRIX;
                default -> null;
            };
        }

        private static String nameOf(Annotation a) {
            return switch (a) {
                case PathParam p -> p.value();
                case QueryParam q -> q.value();
                case HeaderParam h -> h.value();
                case CookieParam c -> c.value();
                case FormParam f -> f.value();
                case MatrixParam m -> m.value();
                case null, default -> null;
            };
        }

        /** The class of {@code type}: itself, the raw class of a parameterized type, or {@code fallback}. */
        static Class<?> rawOf(Type type, Class<?> fallback) {
            if (type instanceof Class<?> c) return c;
            if (type instanceof ParameterizedType p && p.getRawType() instanceof Class<?> c) return c;
            return fallback;
        }

        private static Class<?> elementOf(Type t) {
            if (t instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 1
                    && pt.getActualTypeArguments()[0] instanceof Class<?> c) {
                return c;
            }
            return String.class;
        }
    }
}
