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
package io.vidocq.runtime.spi;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * What an extension adds to the CDI container before it starts, in {@link VidocqExtension#beforeStart}: the beans of
 * the runtime, written against the Jakarta CDI API and the types of this SPI only.
 *
 * <p>The container that Vidocq starts is an implementation detail of the runtime: an extension that must reach it,
 * to hand it to an engine adapter for instance, asks for it with {@link #engine(Class)}, and that surface is versioned
 * with the container, outside the compatibility promise of this SPI (Vidocq/vidocq#1175).</p>
 */
public interface ContainerCustomizer {

    /**
     * Adds a bean of the runtime, created by {@code factory}: a holder that the extension fills before the container
     * starts, for one.
     *
     * <p>Such a bean is not part of the application's deployment as the build saw it, so it leaves the record of the
     * build compatible extensions that the build froze valid: the frozen extensions never see it, give it nothing they
     * would have to act on. It is how an extension adds its own beans; a bean class of the deployment goes through the
     * build instead.</p>
     *
     * @param type    the class of the bean
     * @param factory creates its instance; called by the container, possibly more than once for a
     *                {@code @Dependent} bean
     * @param <T>     the type of the bean
     * @return this customizer
     */
    <T> ContainerCustomizer addHostBean(Class<T> type, Supplier<? extends T> factory);

    /**
     * Adds a class to the deployment as if it belonged to a bean archive whose discovery mode is {@code all}: it
     * becomes a managed bean even without a bean defining annotation, as a class given to
     * {@link jakarta.enterprise.inject.se.SeContainerInitializer#addBeanClasses} does.
     *
     * @param beanClass the class
     * @return this customizer
     */
    ContainerCustomizer addSyntheticArchiveClass(Class<?> beanClass);

    /**
     * The builder of the container that Vidocq starts, for an extension that must reach the container itself, an engine
     * adapter for instance.
     *
     * <p>Vidocq starts Vauban: {@code engine(io.vidocq.jakartaee.vauban.core.container.VaubanContainerBuilder.class)} answers its
     * builder. That type is not part of this SPI, and its compatibility is the container's: a module that asks for it
     * requires {@code io.vidocq.jakartaee.vauban.core} itself.</p>
     *
     * @param type the type of the builder asked for
     * @param <E>  that type
     * @return the builder, or empty when the container is not built by a {@code type}
     */
    <E> Optional<E> engine(Class<E> type);
}
