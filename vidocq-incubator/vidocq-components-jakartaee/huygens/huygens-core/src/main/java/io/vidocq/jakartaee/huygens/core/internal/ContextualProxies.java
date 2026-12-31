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

import io.vidocq.jakartaee.huygens.core.ContextServiceSettings;
import io.vidocq.jakartaee.huygens.core.spi.ContextRunner;
import io.vidocq.jakartaee.huygens.core.spi.ContextualProxyInfo;
import io.vidocq.jakartaee.huygens.core.spi.ContextualProxyProvider;
import jakarta.enterprise.concurrent.spi.ThreadContextProvider;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;

/**
 * The contextual proxies of a {@link jakarta.enterprise.concurrent.ContextService}:
 * the lookup order is each {@link ContextualProxyProvider} of the application
 * class loader, then the {@link Proxy} fallback of {@link ReflectiveProxy}.
 * The context of the calling thread is captured when the proxy is created and
 * applied on each interface method call.
 */
public final class ContextualProxies {

    private ContextualProxies() {
    }

    /**
     * Creates a contextual proxy of {@code instance} implementing exactly
     * {@code interfaces}, with the context of the calling thread captured from
     * the {@code providers} following the {@code settings}. The execution
     * properties are kept by the fallback proxy; {@code null} means none were
     * given, and {@link #getExecutionProperties(Object)} returns {@code null}
     * for such a proxy.
     */
    public static Object createProxy(List<ThreadContextProvider> providers, ContextServiceSettings settings,
            Object instance, Map<String, String> executionProperties, List<Class<?>> interfaces) {
        return createProxy(providers, settings, instance, executionProperties, interfaces,
                ServiceLoader.load(ContextualProxyProvider.class));
    }

    /** Visible for testing: the providers are given explicitly. */
    static Object createProxy(List<ThreadContextProvider> providers, ContextServiceSettings settings,
            Object instance, Map<String, String> executionProperties, List<Class<?>> interfaces,
            Iterable<? extends ContextualProxyProvider> proxyProviders) {
        Objects.requireNonNull(providers);
        Objects.requireNonNull(settings);
        Objects.requireNonNull(instance);
        Objects.requireNonNull(interfaces);
        if (interfaces.isEmpty()) {
            throw new IllegalArgumentException("At least one interface is required");
        }
        for (Class<?> intf : interfaces) {
            if (!intf.isInterface()) {
                throw new IllegalArgumentException("Not an interface: " + intf);
            }
            if (!intf.isInstance(instance)) {
                throw new IllegalArgumentException("The instance does not implement " + intf);
            }
        }
        ContextCapture capture = ContextCapture.capture(providers, settings, executionProperties);
        ContextRunner context = capture.runner();
        for (ContextualProxyProvider provider : proxyProviders) {
            Object proxy = provider.create(interfaces, instance, context);
            if (proxy != null) {
                return proxy;
            }
        }
        return ReflectiveProxy.create(interfaces, instance, context, executionProperties);
    }

    /**
     * The execution properties of a contextual proxy created by this brick, or
     * {@code null} when none were given. A foreign object is refused. Both kinds of
     * proxy are accepted: the generated ones, which carry a
     * {@link io.vidocq.jakartaee.huygens.core.spi.ContextualProxyInfo}, and the
     * {@link Proxy} fallback.
     */
    public static Map<String, String> getExecutionProperties(Object contextualProxy) {
        if (contextualProxy instanceof ContextualProxyInfo info) {
            return info.executionProperties();
        }
        if (contextualProxy != null && Proxy.isProxyClass(contextualProxy.getClass())) {
            var handler = Proxy.getInvocationHandler(contextualProxy);
            if (handler instanceof ReflectiveProxy.ContextualInvocationHandler contextual) {
                return contextual.executionProperties();
            }
        }
        throw new IllegalArgumentException("Not a Huygens contextual proxy: " + contextualProxy);
    }
}
