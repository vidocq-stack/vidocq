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
package io.vidocq.jakartaee.foy.internal.gen;

import io.vidocq.jakartaee.foy.internal.boot.ComponentFactory;
import io.vidocq.jakartaee.foy.spi.gen.AnnotatedEndpoint;
import io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator;
import io.vidocq.jakartaee.foy.spi.gen.MethodCalls;
import io.vidocq.jakartaee.foy.spi.gen.MethodReference;
import jakarta.servlet.ServletException;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The {@link ComponentInstantiator} of a JVM without a web application, found as a Java service: the generated
 * companions and Foy's own fallbacks, without CDI. It sees the classes of the context class loader of the thread that
 * creates it.
 */
public final class StandaloneComponentInstantiator implements ComponentInstantiator {

    private final ClassLoader loader = Thread.currentThread().getContextClassLoader();
    /** Made at the first use, which reads every companion of the loader. Two threads may make one: the first is kept. */
    private final AtomicReference<ComponentFactory> factory = new AtomicReference<>();

    private ComponentFactory factory() {
        ComponentFactory made = factory.get();
        if (made == null) {
            factory.compareAndSet(null, RegistryComponentFactory.forClassLoader(loader));
            made = factory.get();
        }
        return made;
    }

    @Override
    public <T> T newInstance(Class<T> type) throws ServletException {
        return factory().newInstance(type);
    }

    @Override
    public Optional<AnnotatedEndpoint> annotatedEndpoint(Class<?> type) {
        return factory().annotatedEndpoint(type);
    }

    @Override
    public MethodCalls methodCalls(Class<?> type, List<MethodReference> methods) throws ServletException {
        return HiddenMethodCalls.orRefuse(type, methods);
    }
}
