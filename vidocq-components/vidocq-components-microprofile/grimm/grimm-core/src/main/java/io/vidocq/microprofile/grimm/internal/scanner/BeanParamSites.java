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
package io.vidocq.microprofile.grimm.internal.scanner;

import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The parameter sites of a {@code @BeanParam} class (Jakarta REST 4.0 §3.2): its fields, setters and
 * constructor parameters, of the class and its superclasses, that carry a JAX-RS parameter annotation.
 * A nested {@code @BeanParam} site is replaced by the sites of its own class; a class met twice is
 * walked once, so a bean that refers back to itself or to an enclosing bean ends the walk.
 */
final class BeanParamSites {

    private static final List<Class<? extends Annotation>> PARAMETER_ANNOTATIONS = List.of(
            PathParam.class, QueryParam.class, HeaderParam.class, CookieParam.class, MatrixParam.class,
            FormParam.class);

    /** One annotated element: its annotations and the type of the value it receives. */
    record Site(List<Annotation> annotations, Type type) {
        Site {
            annotations = List.copyOf(annotations);
        }

        Site(Annotation[] annotations, Type type) {
            this(List.of(annotations), type);
        }

        /** The annotations, as the array the scanner reads an argument's annotations from. */
        Annotation[] annotationArray() {
            return annotations.toArray(Annotation[]::new);
        }
    }

    private final List<Site> sites = new ArrayList<>();
    private final Set<Class<?>> visited = new HashSet<>();

    private BeanParamSites() {
    }

    /** The parameter sites of the bean whose argument or element has this type. */
    static List<Site> of(Type beanType) {
        BeanParamSites walk = new BeanParamSites();
        walk.walk(beanType);
        return walk.sites;
    }

    private void walk(Type beanType) {
        Class<?> beanClass = rawClass(beanType);
        if (beanClass == null || beanClass.isPrimitive() || beanClass.isArray() || !visited.add(beanClass)) {
            return;
        }
        // Reflection returns members in no specified order: sort them, so that the document is the same
        // from one start to the next. The class comes before its superclasses, constructors last.
        for (Class<?> c = beanClass; c != null && c != Object.class; c = c.getSuperclass()) {
            acceptMembers(c);
        }
        Constructor<?>[] constructors = beanClass.getDeclaredConstructors();
        Arrays.sort(constructors, Comparator.comparing(Constructor::toGenericString));
        for (Constructor<?> constructor : constructors) {
            acceptExecutable(constructor.getParameterAnnotations(), constructor.getGenericParameterTypes());
        }
    }

    /** The fields, by name, then the setters, by name and signature, that one class declares. */
    private void acceptMembers(Class<?> declaringClass) {
        Field[] fields = declaringClass.getDeclaredFields();
        Arrays.sort(fields, Comparator.comparing(Field::getName));
        for (Field field : fields) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()) {
                accept(field.getAnnotations(), field.getGenericType());
            }
        }
        Method[] methods = declaringClass.getDeclaredMethods();
        Arrays.sort(methods, Comparator.comparing(Method::getName).thenComparing(Method::toGenericString));
        for (Method method : methods) {
            if (isSetter(method)) {
                accept(method.getAnnotations(), method.getGenericParameterTypes()[0]);
            }
        }
    }

    private void acceptExecutable(Annotation[][] annotations, Type[] types) {
        // Should a constructor report an implicit parameter in its types and not in its annotations,
        // align on the last parameters, which are the declared ones.
        int offset = Math.max(0, types.length - annotations.length);
        for (int i = 0; i < Math.min(annotations.length, types.length); i++) {
            accept(annotations[i], types[i + offset]);
        }
    }

    private static boolean isSetter(Method method) {
        return method.getParameterCount() == 1 && !Modifier.isStatic(method.getModifiers())
                && !method.isSynthetic() && !method.isBridge();
    }

    private void accept(Annotation[] annotations, Type type) {
        if (has(annotations, BeanParam.class)) {
            walk(type);
            return;
        }
        for (Class<? extends Annotation> parameterAnnotation : PARAMETER_ANNOTATIONS) {
            if (has(annotations, parameterAnnotation)) {
                sites.add(new Site(annotations, type));
                return;
            }
        }
    }

    private static boolean has(Annotation[] annotations, Class<? extends Annotation> type) {
        for (Annotation annotation : annotations) {
            if (type.isInstance(annotation)) {
                return true;
            }
        }
        return false;
    }

    private static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> c) {
            return c;
        }
        if (type instanceof ParameterizedType p && p.getRawType() instanceof Class<?> c) {
            return c;
        }
        return null;
    }
}
