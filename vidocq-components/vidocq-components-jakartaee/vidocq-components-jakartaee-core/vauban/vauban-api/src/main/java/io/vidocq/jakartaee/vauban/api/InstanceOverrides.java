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
package io.vidocq.jakartaee.vauban.api;

import jakarta.enterprise.inject.spi.Bean;

import java.util.List;

/**
 * An instance put behind the client proxies of a normal-scoped bean, for a test: every call through a client proxy of
 * that bean reaches the instance until its {@link Handle} is closed. Interceptors and decorators live in the
 * contextual instance, so the override answers without them; the bean's context is still asked whether it is active.
 *
 * <p>The Vauban {@code BeanManager} implements this interface:
 * {@code CDI.current().getBeanManager() instanceof InstanceOverrides overrides}. Overrides are off unless the
 * container is built with {@code VaubanContainerBuilder.instanceOverrides(true)}, or started through the
 * {@code SeContainerInitializer} with the property {@code io.vidocq.vauban.instanceOverrides} set to {@code true}: a
 * deployed application cannot swap one of its beans.
 */
public interface InstanceOverrides {

    /**
     * The types an override of {@code bean} must be an instance of, all at once: the types its client proxies cast
     * their delegate to. The first is a class ({@code Object} for a proxy of interfaces), the others are interfaces.
     *
     * @throws IllegalArgumentException when {@code bean} is not a normal-scoped bean of this container
     */
    List<Class<?>> overridableTypes(Bean<?> bean);

    /**
     * Puts {@code instance} behind the client proxies of {@code bean} until the returned handle is closed.
     *
     * @throws IllegalArgumentException when {@code bean} is not a normal-scoped bean of this container, or when
     *                                  {@code instance} is not an instance of every type of
     *                                  {@link #overridableTypes(Bean)}
     * @throws IllegalStateException    when overrides are off in this container, when the container is closed, or
     *                                  when {@code bean} already has one
     * @throws NullPointerException     when {@code instance} is {@code null}
     */
    Handle override(Bean<?> bean, Object instance);

    /** The handle of one override: closing it puts the bean back; closing it again does nothing. */
    interface Handle extends AutoCloseable {

        @Override
        void close();
    }
}
