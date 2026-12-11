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

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The declarations a resource method overrides or implements in each supertype of the resource class, and the
 * security annotation each carries ({@link RolesAllowedDynamicFeature}).
 *
 * <p>A declaration matches by name and parameter types, or, for a generic one, by the parameter types it takes once
 * the type arguments the resource class gives its type are in: {@code create(String)} of a class that implements
 * {@code Repository<String>} implements {@code create(T)}, whose erased parameter is {@code Object}
 * (BUG-20261211-42). A JAX-RS runtime may hand over that typed implementation, not the interface method nor the
 * bridge.</p>
 *
 * <p>A generic signature that names a class missing at run time cannot be read (BUG-20261211-46). A candidate whose
 * generic parameter types cannot be read matches when each of its erased parameter types takes the parameter type of
 * the method: it may be the declaration, and an override always passes that test. A supertype whose generic
 * supertypes cannot be read leaves only the type arguments it gives unknown; a type parameter left unknown that way
 * takes the same test. Matching more declarations only adds constraints, so a declaration that may apply does.</p>
 *
 * <p>A type whose declared methods cannot all be linked, one of them naming a class missing at run time, is read from
 * its class file instead ({@link ClassFileDeclarations}, BUG-20261211-41).</p>
 */
final class OverriddenDeclarations {

    private final Class<?> resourceClass;
    /** The type argument of each type parameter of a supertype of {@link #resourceClass}; computed on first use. */
    private Map<TypeVariable<?>, Type> typeArguments;
    /** The supertypes whose type arguments cannot be read: listed by a type whose generic supertypes cannot be. */
    private final Set<Class<?>> unknownArguments = new HashSet<>();

    /** @param resourceClass the class whose supertypes are searched, the one that gives them their type arguments */
    OverriddenDeclarations(Class<?> resourceClass) {
        this.resourceClass = resourceClass;
    }

    /**
     * The security annotation of each method of {@code type} that {@code method} overrides or implements
     * ({@link Constraint#NONE} for one without); empty when {@code type} declares none.
     */
    List<Constraint> in(Class<?> type, Method method) {
        List<Method> declared;
        try {
            declared = declaredIn(type, method);
        } catch (LinkageError unlinkable) {
            // A method of the type names a class missing at run time: its class file still says what it declares.
            return ClassFileDeclarations.in(type, method, unlinkable);
        }
        List<Constraint> found = new ArrayList<>();
        for (Method m : declared) found.add(RolesAllowedDynamicFeature.readOn(m));
        return found;
    }

    private List<Method> declaredIn(Class<?> type, Method method) {
        Method exact = declaredOrNull(type, method);
        if (exact != null && overridable(exact.getModifiers())) return List.of(exact);
        List<Method> generic = new ArrayList<>();
        for (Method candidate : type.getDeclaredMethods()) {
            if (implementsGenerically(candidate, method)) generic.add(candidate);
        }
        return generic;
    }

    private static Method declaredOrNull(Class<?> type, Method method) {
        try {
            return type.getDeclaredMethod(method.getName(), method.getParameterTypes());
        } catch (NoSuchMethodException _) {
            return null;
        }
    }

    /** Whether a subclass method can override a method of these modifiers. */
    static boolean overridable(int modifiers) {
        return !Modifier.isPrivate(modifiers) && !Modifier.isStatic(modifiers);
    }

    /** Whether {@code candidate}, generic, takes the parameter types of {@code method} with its type arguments. */
    private boolean implementsGenerically(Method candidate, Method method) {
        if (!candidate.getName().equals(method.getName())
                || candidate.getParameterCount() != method.getParameterCount()
                || candidate.isBridge() || candidate.isSynthetic()
                || !overridable(candidate.getModifiers())
                || Arrays.equals(candidate.getParameterTypes(), method.getParameterTypes())) {
            return false;
        }
        Class<?>[] declared = candidate.getParameterTypes();
        Class<?>[] actual = method.getParameterTypes();
        try {
            Type[] generic = candidate.getGenericParameterTypes();
            boolean same = true;
            for (int i = 0; i < actual.length && same; i++) same = takes(erasure(generic[i]), declared[i], actual[i]);
            return same;
        } catch (RuntimeException | LinkageError _) {
            // A generic signature that cannot be read: the candidate may be the declaration if its erasure takes the
            // parameters of the method (BUG-20261211-46).
            return assignable(declared, actual);
        }
    }

    /**
     * Whether a parameter of the class {@code resolved} takes one of the class {@code actual}; when {@code resolved}
     * is unknown, whether its erasure {@code declared} may.
     */
    private static boolean takes(Class<?> resolved, Class<?> declared, Class<?> actual) {
        return resolved != null ? resolved == actual : declared.isAssignableFrom(actual);
    }

    private static boolean assignable(Class<?>[] declared, Class<?>[] actual) {
        boolean all = true;
        for (int i = 0; i < actual.length && all; i++) all = declared[i].isAssignableFrom(actual[i]);
        return all;
    }

    /**
     * The class {@code type} stands for, once the type arguments of {@link #resourceClass} are in; {@code null} when it
     * is a type parameter whose type argument cannot be read.
     */
    private Class<?> erasure(Type type) {
        return switch (type) {
            case Class<?> c -> c;
            case ParameterizedType parameterized -> erasure(parameterized.getRawType());
            case GenericArrayType array -> {
                Class<?> component = erasure(array.getGenericComponentType());
                yield component == null ? null : component.arrayType();
            }
            case TypeVariable<?> variable -> argumentOf(variable);
            default -> Object.class; // a wildcard, which is never the type of a parameter
        };
    }

    /**
     * The class the type argument of {@code variable} stands for: the bound of {@code variable} when nothing gives it
     * one, {@code null} when what gives it one cannot be read.
     */
    private Class<?> argumentOf(TypeVariable<?> variable) {
        Type argument = typeArguments().get(variable);
        if (argument != null) return erasure(argument);
        if (variable.getGenericDeclaration() instanceof Class<?> declaring && unknownArguments.contains(declaring)) {
            return null;
        }
        return erasure(variable.getBounds()[0]);
    }

    /** What {@link #resourceClass} and its supertypes give the type parameters of the types they extend. */
    private Map<TypeVariable<?>, Type> typeArguments() {
        if (typeArguments == null) {
            Map<TypeVariable<?>, Type> found = new HashMap<>();
            Set<Class<?>> seen = new HashSet<>();
            Deque<Class<?>> pending = new ArrayDeque<>(List.of(resourceClass));
            while (!pending.isEmpty()) {
                Class<?> type = pending.poll();
                if (seen.add(type)) {
                    for (Type parent : genericSupertypes(type)) pending.add(bind(parent, found));
                }
            }
            typeArguments = found;
        }
        return typeArguments;
    }

    /**
     * The generic superclass and interfaces of {@code type}. Those whose generic signature cannot be read, one naming a
     * class missing at run time, come as classes, and are recorded in {@link #unknownArguments}: one supertype that
     * cannot be read does not hide the type arguments of the others.
     */
    private List<Type> genericSupertypes(Class<?> type) {
        List<Type> parents = new ArrayList<>();
        try {
            parents.addAll(List.of(type.getGenericInterfaces()));
        } catch (RuntimeException | LinkageError _) {
            List<Class<?>> interfaces = List.of(type.getInterfaces());
            parents.addAll(interfaces);
            unknownArguments.addAll(interfaces);
        }
        Class<?> superclass = type.getSuperclass();
        if (superclass != null) {
            try {
                parents.add(type.getGenericSuperclass());
            } catch (RuntimeException | LinkageError _) {
                parents.add(superclass);
                unknownArguments.add(superclass);
            }
        }
        return parents;
    }

    /** Records the type arguments {@code parent} gives, and returns its class. */
    private static Class<?> bind(Type parent, Map<TypeVariable<?>, Type> typeArguments) {
        if (parent instanceof ParameterizedType parameterized) {
            Class<?> raw = (Class<?>) parameterized.getRawType();
            TypeVariable<?>[] parameters = raw.getTypeParameters();
            Type[] arguments = parameterized.getActualTypeArguments();
            for (int i = 0; i < parameters.length; i++) typeArguments.put(parameters[i], arguments[i]);
            return raw;
        }
        return (Class<?>) parent;
    }
}
