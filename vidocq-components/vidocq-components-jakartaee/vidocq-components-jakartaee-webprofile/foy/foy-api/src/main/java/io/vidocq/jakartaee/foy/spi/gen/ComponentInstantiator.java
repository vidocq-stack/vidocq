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

import jakarta.servlet.ServletException;

import java.util.List;
import java.util.Optional;

/**
 * Creates application components through Foy's component factory (with CDI injection when a
 * CDI container is present). Foy publishes one as the {@code ServletContext} attribute
 * {@link #ATTRIBUTE}, so a module such as {@code foy-websocket} can instantiate its endpoints
 * without depending on Foy's internals.
 */
public interface ComponentInstantiator {

    /** Name of the {@code ServletContext} attribute holding the instantiator. */
    String ATTRIBUTE = "io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator";

    /**
     * Creates an instance of {@code type}.
     *
     * @param type the component class
     * @param <T>  the component type
     * @return a new, injected instance
     * @throws ServletException when the instance cannot be created
     */
    <T> T newInstance(Class<T> type) throws ServletException;

    /**
     * Creates an instance of {@code type} that ends before the application does, such as an endpoint, which ends with
     * its connection.
     *
     * @param type the component class
     * @param <T>  the component type
     * @return a new, injected instance, with what destroys it
     * @throws ServletException when the instance cannot be created
     */
    default <T> ComponentInstance<T> createInstance(Class<T> type) throws ServletException {
        return ComponentInstance.of(newInstance(type));
    }

    /**
     * Runs {@code callback}, a call into the application outside a servlet request, with a CDI request context of its
     * own; with the one of the calling thread when it is active already, and without any when there is no CDI
     * container. What {@code callback} throws propagates.
     *
     * @param callback the call
     */
    default void inRequestContext(Runnable callback) {
        callback.run();
    }

    /**
     * What calls the annotated methods of a WebSocket endpoint.
     *
     * @param type the endpoint class
     * @return its generated companion, empty when it has none
     */
    default Optional<AnnotatedEndpoint> annotatedEndpoint(Class<?> type) {
        return Optional.empty();
    }

    /**
     * The calls of the methods of a class no companion calls: its build did not run Foy's annotation processor.
     *
     * @param type    the class of the instances the methods are called on
     * @param methods the methods, each called by its index
     * @return their calls
     * @throws ServletException when the container cannot call one, for example because its package is neither open to
     *                          {@code io.vidocq.jakartaee.foy.core} nor exported
     */
    default MethodCalls methodCalls(Class<?> type, List<MethodReference> methods) throws ServletException {
        throw new ServletException("This container only calls the methods foy-processor saw, not those of "
                + type.getName());
    }
}
