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
package io.vidocq.jakartaee.foy.spi.gen;

import java.util.Objects;

/**
 * An instance Foy's component factory created, with what ends it: the caller calls {@link #destroy()} when it no longer
 * uses the instance.
 *
 * @param instance    the instance
 * @param destruction destroys what was created with the instance: for a {@code @Dependent} CDI bean, the bean itself,
 *                    {@code @PreDestroy} included, and its dependent objects; nothing for the instance of a wider
 *                    scope, nor without CDI
 * @param <T>         the component type
 */
public record ComponentInstance<T>(T instance, Runnable destruction) {

    public ComponentInstance {
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(destruction, "destruction");
    }

    /** An instance nothing has to destroy. */
    public static <T> ComponentInstance<T> of(T instance) {
        return new ComponentInstance<>(instance, () -> { });
    }

    /** Destroys the instance; call it once. */
    public void destroy() {
        destruction.run();
    }
}
