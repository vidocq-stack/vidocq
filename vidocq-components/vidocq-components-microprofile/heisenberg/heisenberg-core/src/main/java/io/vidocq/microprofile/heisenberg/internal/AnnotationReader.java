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
package io.vidocq.microprofile.heisenberg.internal;

import io.vidocq.microprofile.heisenberg.spi.gen.FaultToleranceCompanion;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import org.eclipse.microprofile.faulttolerance.Asynchronous;
import org.eclipse.microprofile.faulttolerance.Bulkhead;
import org.eclipse.microprofile.faulttolerance.CircuitBreaker;
import org.eclipse.microprofile.faulttolerance.Fallback;
import org.eclipse.microprofile.faulttolerance.Retry;
import org.eclipse.microprofile.faulttolerance.Timeout;

/**
 * Reads Fault Tolerance annotations with method > class precedence.
 */
public final class AnnotationReader {

    private AnnotationReader() {}

    public static FaultToleranceAnnotations read(Method method) {
        return read(method, method.getDeclaringClass());
    }

    public static FaultToleranceAnnotations read(Method method, Class<?> beanClassHint) {
        Class<?> beanClass = beanClassHint != null ? beanClassHint : method.getDeclaringClass();
        FaultToleranceCompanion companion = Companions.of(beanClass);
        if (companion != null) {
            FaultToleranceCompanion.Policies policies =
                    companion.policies(FaultToleranceCompanion.methodKey(method.getName(), method.getParameterTypes()));
            return policies == null ? NONE : new FaultToleranceAnnotations(policies.retry(), policies.timeout(),
                    policies.circuitBreaker(), policies.bulkhead(), policies.fallback(), policies.asynchronous());
        }
        FaultToleranceAnnotations read = reflectively(method, beanClass);
        if (!read.equals(NONE)) {
            Companions.reflecting(beanClass);
        }
        return read;
    }

    private static final FaultToleranceAnnotations NONE =
            new FaultToleranceAnnotations(null, null, null, null, null, null);

    /** The annotations by reflection, for a bean class compiled without the Heisenberg processor. */
    public static FaultToleranceAnnotations reflectively(Method method, Class<?> beanClass) {
        return new FaultToleranceAnnotations(
                select(method, beanClass, Retry.class),
                select(method, beanClass, Timeout.class),
                select(method, beanClass, CircuitBreaker.class),
                select(method, beanClass, Bulkhead.class),
                select(method, beanClass, Fallback.class),
                select(method, beanClass, Asynchronous.class)
        );
    }

    private static <A extends Annotation> A select(Method method, Class<?> beanClass, Class<A> annotationType) {
        A methodLevel = method.getAnnotation(annotationType);
        if (methodLevel != null) {
            return methodLevel;
        }

        // If the intercepted method comes from a superclass/interface, try the concrete bean hierarchy too.
        Method runtimeMethod = findMethod(beanClass, method);
        if (runtimeMethod != null) {
            A runtimeMethodLevel = runtimeMethod.getAnnotation(annotationType);
            if (runtimeMethodLevel != null) {
                return runtimeMethodLevel;
            }
        }

        A classLevel = findClassAnnotation(beanClass, annotationType);
        if (classLevel != null) {
            return classLevel;
        }
        return findClassAnnotation(method.getDeclaringClass(), annotationType);
    }

    private static Method findMethod(Class<?> beanClass, Method interceptedMethod) {
        if (beanClass == null) {
            return null;
        }
        Class<?> current = beanClass;
        while (current != null && current != Object.class) {
            try {
                return current.getDeclaredMethod(interceptedMethod.getName(), interceptedMethod.getParameterTypes());
            } catch (NoSuchMethodException _) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private static <A extends Annotation> A findClassAnnotation(Class<?> start, Class<A> annotationType) {
        Class<?> current = start;
        while (current != null && current != Object.class) {
            A found = current.getAnnotation(annotationType);
            if (found != null) {
                return found;
            }
            current = current.getSuperclass();
        }
        return null;
    }

    public record FaultToleranceAnnotations(
            Retry retry,
            Timeout timeout,
            CircuitBreaker circuitBreaker,
            Bulkhead bulkhead,
            Fallback fallback,
            Asynchronous asynchronous
    ) {

        /**
         * Whether the method carries any Fault Tolerance annotation, enabled or not. The binding is added to the
         * whole class, so a method without one, a fallback method for one, is intercepted too, and is no FT method
         * (BUG-014).
         */
        public boolean any() {
            return retry != null || timeout != null || circuitBreaker != null || bulkhead != null || fallback != null
                    || asynchronous != null;
        }
    }
}
