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

/**
 * What a generated {@link WebComponent} also is when its class is an annotated WebSocket endpoint
 * ({@code @ServerEndpoint} or {@code @ClientEndpoint}): the endpoint's annotations as plain values, and a direct call of each of its annotated
 * methods. The caller builds the arguments, so that every conversion lives in one place.
 */
public interface AnnotatedEndpoint {

    /** What the annotations of the endpoint class say. */
    EndpointDescriptor endpoint();

    /**
     * Calls one annotated method.
     *
     * @param method    the index of the method in {@link EndpointDescriptor#methods()}
     * @param target    the endpoint instance
     * @param arguments one per parameter, in order; a primitive one boxed, never {@code null}
     * @return what the method returns, {@code null} for a {@code void} one
     * @throws IllegalArgumentException when there is no such method
     * @throws Throwable                what the method throws, as it is
     */
    @SuppressWarnings("java:S112") // the application's method may declare any Throwable, and the caller needs it as it is
    Object call(int method, Object target, Object[] arguments) throws Throwable;
}
