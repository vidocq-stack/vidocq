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
package io.vidocq.huygens.core.internal;

import java.io.Serializable;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Creates contextual object proxies for {@link HuygensContextService}. Direction
 * decided by the maintainer on 2026-12-25 (PLAN.md): code generation first — the
 * {@link ClassFileProxyGenerator} builds the proxy class with the Class-File API —
 * and the JDK dynamic proxy only as a documented fallback, so the brick keeps working
 * on stacks where generation cannot run (other containers, restrictive modules) and
 * can be tested there.
 *
 * <p>Both paths share the same semantics: the context is captured at creation (with
 * the execution properties, if any) and applied around every interface method
 * invocation; {@code Object} methods delegate to the instance without context.
 */
public final class ContextualProxyFactory {

    private static final System.Logger LOG = System.getLogger(ContextualProxyFactory.class.getName());

    private final ContextCapture contextCapture;
    private final Map<String, ContextTreatment> treatments;
    private final ProxyGenerator generator;

    public ContextualProxyFactory(ContextCapture contextCapture) {
        this(contextCapture, Map.of(), new ClassFileProxyGenerator());
    }

    public ContextualProxyFactory(ContextCapture contextCapture, Map<String, ContextTreatment> treatments) {
        this(contextCapture, treatments, new ClassFileProxyGenerator());
    }

    ContextualProxyFactory(ContextCapture contextCapture, ProxyGenerator generator) {
        this(contextCapture, Map.of(), generator);
    }

    ContextualProxyFactory(ContextCapture contextCapture, Map<String, ContextTreatment> treatments,
            ProxyGenerator generator) {
        this.contextCapture = contextCapture;
        this.treatments = Map.copyOf(treatments);
        this.generator = generator;
    }

    /**
     * Creates a contextual proxy of {@code instance} implementing {@code interfaces}.
     *
     * @param props the execution properties passed to the providers at capture, and
     *              readable back through {@link ContextualProxy#executionProperties()};
     *              {@code null} when the proxy is created without properties
     * @throws IllegalArgumentException      if the instance does not implement all the
     *                                       interfaces
     * @throws UnsupportedOperationException if an interface is {@link Serializable}:
     *                                       thread context snapshots are not
     *                                       serializable
     */
    @SuppressWarnings("java:S1181") // Throwable is deliberate: ANY generation failure (LinkageError included) falls back to the documented JDK dynamic proxy
    public Object create(Object instance, Map<String, String> props, Class<?>... interfaces) {
        Objects.requireNonNull(instance, "instance");
        if (interfaces == null || interfaces.length == 0) {
            throw new IllegalArgumentException("at least one interface is required");
        }
        for (var intf : interfaces) {
            if (intf == null || !intf.isInterface()) {
                throw new IllegalArgumentException("not an interface: " + intf);
            }
            if (!intf.isInstance(instance)) {
                throw new IllegalArgumentException(
                        "instance of " + instance.getClass().getName() + " does not implement " + intf.getName());
            }
            if (Serializable.class.isAssignableFrom(intf)) {
                throw new UnsupportedOperationException(
                        "serializable contextual proxies are not supported: thread context snapshots are not serializable");
            }
        }
        var captured = contextCapture.capture(props != null ? props : Map.of(), treatments);
        var storedProps = props != null ? Map.copyOf(props) : null;
        try {
            var proxyClass = generator.generate(List.of(interfaces));
            return proxyClass
                    .getConstructor(Object.class, ContextCapture.CapturedContext.class, Map.class)
                    .newInstance(instance, captured, storedProps);
        } catch (Throwable generationFailure) {
            // Documented fallback (PLAN.md): the JDK dynamic proxy, same dispatch
            // semantics, for stacks where class generation cannot run.
            LOG.log(System.Logger.Level.DEBUG,
                    "contextual proxy generation failed, falling back to the JDK dynamic proxy", generationFailure);
            var fallbackInterfaces = new Class<?>[interfaces.length + 1];
            System.arraycopy(interfaces, 0, fallbackInterfaces, 0, interfaces.length);
            fallbackInterfaces[interfaces.length] = ContextualProxy.class;
            return java.lang.reflect.Proxy.newProxyInstance(
                    ContextualProxyFactory.class.getClassLoader(),
                    fallbackInterfaces,
                    new ContextualInvocationHandler(instance, captured, storedProps));
        }
    }
}
