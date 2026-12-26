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
package io.vidocq.runtime.tck.huygens;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit5.ArquillianExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Runs the {@code @BeforeEach}/{@code @AfterEach} bodies that the Arquillian **Local**
 * protocol skips. Arquillian's JUnit 5 extension intercepts every lifecycle method
 * invocation and, for an in-container test that is not {@code @RunAsClient}, calls
 * {@code invocation.skip()}: the client never runs the body, expecting the container's
 * test runner to run it. The Local protocol's executer invokes only the test method
 * itself, so the lifecycle would run nowhere — and the TCK classes that keep static
 * state between methods (a counter reset in {@code @BeforeEach}) fail on the second
 * method. This shim invokes the lifecycle bodies reflectively on the test instance,
 * once per method, for the Arquillian tests of this runner; plain JUnit tests and
 * {@code @RunAsClient} tests are left to their own lifecycle.
 *
 * <p>Auto-registered through {@code META-INF/services/org.junit.jupiter.api.extension.Extension}
 * like {@link TckMethodExcludes}.
 */
public final class TckLifecycleShim implements BeforeEachCallback, AfterEachCallback {

    private static final Map<Class<?>, Boolean> ARQUILLIAN_TEST = new ConcurrentHashMap<>();

    @Override
    public void beforeEach(ExtensionContext context) throws Exception {
        if (isSkippedByArquillian(context)) {
            invokeLifecycle(context.getRequiredTestClass(), context.getRequiredTestInstance(),
                    BeforeEach.class, true);
        }
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        if (isSkippedByArquillian(context)) {
            invokeLifecycle(context.getRequiredTestClass(), context.getRequiredTestInstance(),
                    AfterEach.class, false);
        }
    }

    /**
     * Whether Arquillian's extension skips the lifecycle bodies for this test: the class
     * carries the Arquillian extension (directly or through a meta-annotation such as the
     * TCK's {@code @Web}) and the test is not {@code @RunAsClient}.
     */
    private static boolean isSkippedByArquillian(ExtensionContext context) {
        Class<?> testClass = context.getRequiredTestClass();
        if (!ARQUILLIAN_TEST.computeIfAbsent(testClass, TckLifecycleShim::isArquillianTest)) {
            return false;
        }
        return !context.getRequiredTestMethod().isAnnotationPresent(RunAsClient.class)
                && !testClass.isAnnotationPresent(RunAsClient.class);
    }

    private static boolean isArquillianTest(Class<?> testClass) {
        for (Class<?> type = testClass; type != null && type != Object.class; type = type.getSuperclass()) {
            if (carriesArquillianExtension(type.getAnnotations(), 0)) {
                return true;
            }
        }
        return false;
    }

    private static boolean carriesArquillianExtension(Annotation[] annotations, int depth) {
        if (depth > 4) {
            return false;
        }
        for (Annotation annotation : annotations) {
            Class<? extends Annotation> type = annotation.annotationType();
            if (type == ExtendWith.class
                    && Arrays.asList(((ExtendWith) annotation).value()).contains(ArquillianExtension.class)) {
                return true;
            }
            if (type.getName().startsWith("java.lang") || type == ExtendWith.class) {
                continue;
            }
            if (carriesArquillianExtension(type.getAnnotations(), depth + 1)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Invokes every method annotated with {@code annotation} on the instance, superclass
     * first for {@code @BeforeEach}, subclass first for {@code @AfterEach} (the JUnit
     * ordering), methods of one class sorted by name for determinism.
     */
    @SuppressWarnings("java:S3011") // lifecycle methods may be private or protected: running them is the point of the shim
    private static void invokeLifecycle(Class<?> testClass, Object instance,
            Class<? extends Annotation> annotation, boolean superclassFirst) throws Exception {
        List<Class<?>> hierarchy = new ArrayList<>();
        for (Class<?> type = testClass; type != null && type != Object.class; type = type.getSuperclass()) {
            hierarchy.add(type);
        }
        if (superclassFirst) {
            hierarchy = hierarchy.reversed();
        }
        for (Class<?> type : hierarchy) {
            Method[] methods = type.getDeclaredMethods();
            Arrays.sort(methods, Comparator.comparing(Method::getName));
            for (Method method : methods) {
                if (!method.isAnnotationPresent(annotation) || Modifier.isStatic(method.getModifiers())
                        || method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                method.setAccessible(true);
                try {
                    method.invoke(instance);
                } catch (InvocationTargetException e) {
                    if (e.getCause() instanceof Exception cause) {
                        throw cause;
                    }
                    throw e;
                }
            }
        }
    }
}
