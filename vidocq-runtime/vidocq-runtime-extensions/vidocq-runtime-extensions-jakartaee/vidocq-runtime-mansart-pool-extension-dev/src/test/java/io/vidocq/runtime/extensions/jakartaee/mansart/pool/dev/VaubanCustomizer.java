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
package io.vidocq.runtime.extensions.jakartaee.mansart.pool.dev;

import io.vidocq.runtime.spi.ContainerCustomizer;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * What the runtime hands {@code beforeStart}, over a Vauban builder of the test: the runtime's own adapter is not
 * public (Vidocq/vidocq#1175).
 *
 * @param builder the builder the test builds its container with, or only hands the extension
 */
record VaubanCustomizer(VaubanContainerBuilder builder) implements ContainerCustomizer {

    /** Over a builder the test does not build. */
    VaubanCustomizer() {
        this(new VaubanContainerBuilder());
    }

    @Override
    public <T> ContainerCustomizer addHostBean(Class<T> type, Supplier<? extends T> factory) {
        builder.addHostBean(type, factory::get);
        return this;
    }

    @Override
    public ContainerCustomizer addSyntheticArchiveClass(Class<?> beanClass) {
        builder.addSyntheticArchiveClass(beanClass);
        return this;
    }

    @Override
    public <E> Optional<E> engine(Class<E> type) {
        return type.isInstance(builder) ? Optional.of(type.cast(builder)) : Optional.empty();
    }
}
