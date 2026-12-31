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
package io.vidocq.microprofile.heisenberg.cdi.internal;

import io.vidocq.microprofile.heisenberg.internal.Circuit;
import io.vidocq.microprofile.heisenberg.internal.CircuitBreakerStateRegistry;
import io.vidocq.microprofile.heisenberg.internal.ConfigResolver;
import java.util.concurrent.ConcurrentHashMap;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Initialized;
import jakarta.enterprise.event.Observes;

/**
 * Global Circuit Breaker state registry — CDI {@code @ApplicationScoped} bean.
 *
 * <p>Holds the {@link Circuit} of each guarded method, by a stable key: {@code ClassName#methodName}.</p>
 */
@ApplicationScoped
public class StateRegistryBean implements CircuitBreakerStateRegistry {

    private final ConcurrentHashMap<String, Circuit> circuits = new ConcurrentHashMap<>();

    /**
     * A deployment starts: the policies resolved from the configuration of a previous one, in the same JVM and
     * possibly under the same {@code Config} instance, are resolved again on their next invocation.
     */
    void deploymentStarted(@Observes @Initialized(ApplicationScoped.class) Object event) {
        ConfigResolver.configurationChanged();
    }

    @Override
    public Circuit circuit(String beanClass, String methodName) {
        return circuits.computeIfAbsent(beanClass + "#" + methodName, Circuit::new);
    }
}
