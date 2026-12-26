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
package io.vidocq.vauban.api;

/**
 * SPI for additional member injection on bean instances, discovered by the container through
 * {@link java.util.ServiceLoader} and invoked on every created instance <strong>after</strong>
 * its {@code @Inject} fields and initializer methods and <strong>before</strong> its
 * {@code @PostConstruct} callback.
 *
 * <p>It lives in {@code vauban-api} (not {@code vauban-core}) on purpose, like
 * {@link VaubanComponentProvider}: a module declares it as a service, so the service type must
 * be compile-visible to that module's {@code module-info}. vauban-core itself stays a CDI Lite
 * container — the hook exists so the Jakarta EE layer (the {@code vauban-ee} module) can inject
 * {@code @Resource} fields and methods without vauban-core depending on any EE API.
 *
 * <p>Implementations must be tolerant: a contributor that fails on one instance must not
 * prevent the container from creating the others.
 */
public interface InjectionContributor {

    /**
     * Injects the additional members of one freshly created bean instance.
     *
     * @param instance  the bean instance, already injected with its {@code @Inject} members
     * @param beanClass the bean class, unwrapped from any intercepted subclass
     */
    void contribute(Object instance, Class<?> beanClass);
}
