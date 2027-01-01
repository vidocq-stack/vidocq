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
package io.vidocq.jakartaee.huygens.core.internal;

import io.vidocq.jakartaee.huygens.core.spi.ContextRunner;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The fallback contextual proxy, a {@link Proxy} used when no
 * {@link io.vidocq.jakartaee.huygens.core.spi.ContextualProxyProvider} has a
 * class for exactly the requested interfaces. Each interface method call runs
 * in the captured context; the {@link Object} methods reach the instance
 * without it. A warning is logged once per interface list.
 */
final class ReflectiveProxy {

    static System.Logger logger = System.getLogger(ReflectiveProxy.class.getName());
    static final Set<List<Class<?>>> warned = ConcurrentHashMap.newKeySet();

    private ReflectiveProxy() {
    }

    static Object create(List<Class<?>> interfaces, Object instance, ContextRunner context,
            Map<String, String> executionProperties) {
        List<Class<?>> key = List.copyOf(interfaces);
        if (warned.add(key)) {
            logger.log(System.Logger.Level.WARNING,
                    "No ContextualProxyProvider for " + key + ", falling back to java.lang.reflect.Proxy");
        }
        InvocationHandler handler = new ContextualInvocationHandler(instance, context, executionProperties);
        ClassLoader loader = instance.getClass().getClassLoader();
        return Proxy.newProxyInstance(loader, interfaces.toArray(Class<?>[]::new), handler);
    }

    /** The invocation handler of the fallback proxy. */
    static final class ContextualInvocationHandler implements InvocationHandler {

        private final Object instance;
        private final ContextRunner context;
        private final Map<String, String> executionProperties;

        ContextualInvocationHandler(Object instance, ContextRunner context, Map<String, String> executionProperties) {
            this.instance = instance;
            this.context = context;
            this.executionProperties = executionProperties != null ? Map.copyOf(executionProperties) : null;
        }

        Map<String, String> executionProperties() {
            return executionProperties;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return invokeUnwrapped(method, args);
            }
            ContextRunner.Scope scope = context.enter();
            try {
                return invokeUnwrapped(method, args);
            } finally {
                scope.close();
            }
        }

        @SuppressWarnings("java:S112") // The proxy rethrows whatever the method threw, a bare Throwable included.
        private Object invokeUnwrapped(Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(instance, args);
            } catch (InvocationTargetException e) {
                throw e.getTargetException();
            } catch (IllegalAccessException e) {
                String packageName = method.getDeclaringClass().getPackageName();
                throw new IllegalStateException("Cannot invoke " + method + " reflectively: the package "
                        + packageName + " of " + method.getDeclaringClass().getName()
                        + " is not open to " + ReflectiveProxy.class.getModule().getName()
                        + ". Add --add-opens " + packageName + "="
                        + ReflectiveProxy.class.getModule().getName(), e);
            }
        }
    }
}
