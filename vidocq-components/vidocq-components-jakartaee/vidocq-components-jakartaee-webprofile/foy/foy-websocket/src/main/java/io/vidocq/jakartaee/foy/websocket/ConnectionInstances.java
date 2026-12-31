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
package io.vidocq.jakartaee.foy.websocket;

import io.vidocq.jakartaee.foy.spi.gen.ComponentInstance;
import io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator;
import jakarta.servlet.ServletException;

import java.util.ArrayList;
import java.util.List;

/** The endpoint, the encoders and the decoders Foy creates for one connection, and destroys with it. */
final class ConnectionInstances {

    private static final System.Logger LOG = System.getLogger(ConnectionInstances.class.getName());

    private final ComponentInstantiator instantiator;
    /** In the order of their creation. */
    private final List<ComponentInstance<?>> created = new ArrayList<>();

    /** @param instantiator the component factory of the application, {@code null} when there is none */
    ConnectionInstances(ComponentInstantiator instantiator) {
        this.instantiator = instantiator;
    }

    /**
     * A new instance from the component factory of the application.
     *
     * @throws InstantiationException when the factory cannot create it, the cause attached
     */
    <T> T newInstance(Class<T> type) throws InstantiationException {
        if (instantiator == null) {
            throw new InstantiationException("no component instantiator in this web application for "
                    + type.getName());
        }
        try {
            ComponentInstance<T> instance = instantiator.createInstance(type);
            created.add(instance);
            return instance.instance();
        } catch (ServletException e) {
            var failure = new InstantiationException("cannot instantiate " + type.getName());
            failure.initCause(e);
            throw failure;
        }
    }

    /** Leaves what {@link #newInstance} created so far to the application, which may share it between connections. */
    void leave() {
        created.clear();
    }

    /**
     * Destroys what {@link #newInstance} created, the last one first: with the connection, or with a handshake that
     * opens none. One that fails is logged and the others are destroyed. Nothing is destroyed twice.
     */
    void destroy() {
        while (!created.isEmpty()) {
            ComponentInstance<?> last = created.removeLast();
            try {
                last.destroy();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, () -> "The destruction of "
                        + last.instance().getClass().getName() + " failed", e);
            }
        }
    }
}
