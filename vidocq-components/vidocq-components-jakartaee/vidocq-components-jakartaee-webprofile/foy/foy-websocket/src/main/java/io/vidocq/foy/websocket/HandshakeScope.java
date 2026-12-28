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
package io.vidocq.foy.websocket;

import io.vidocq.foy.spi.gen.ComponentInstance;
import io.vidocq.foy.spi.gen.ComponentInstantiator;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * What the container default configurator needs during one handshake, bound to
 * {@link #CURRENT} around the configurator calls (WEBSOCKET.md section 5.2): the configurator
 * methods receive no context, and a {@code ThreadLocal} is not allowed in Foy.
 *
 * @param instantiator the component factory of the web application, {@code null} when the
 *                     container published none
 * @param origins      the origin policy of the web application
 * @param host         the request's {@code Host} header, {@code null} when the request has none
 *                     or several: the origin check then fails closed for any origin the policy
 *                     does not list
 * @param secure       whether the handshake arrived on a secure connection, the request's {@code isSecure()}:
 *                     the scheme the policy compares when it requires the same scheme
 * @param created      what this handshake created, in order: the connection owns it once open
 */
record HandshakeScope(ComponentInstantiator instantiator, OriginPolicy origins, String host, boolean secure,
                      List<ComponentInstance<?>> created) {

    private static final System.Logger LOG = System.getLogger(HandshakeScope.class.getName());

    /** The scope of the handshake running on this thread; unbound outside a handshake. */
    static final ScopedValue<HandshakeScope> CURRENT = ScopedValue.newInstance();

    /** The scope of {@code request}'s handshake. */
    static HandshakeScope of(HttpServletRequest request, ComponentInstantiator instantiator, OriginPolicy origins) {
        Enumeration<String> lines = request.getHeaders("Host");
        List<String> hosts = lines == null ? List.of() : Collections.list(lines);
        return new HandshakeScope(instantiator, origins, hosts.size() == 1 ? hosts.getFirst() : null,
                request.isSecure(), new ArrayList<>());
    }

    /** Whether the policy lets a handshake with this {@code Origin} header ({@code null}: none) open. */
    boolean allowsOrigin(String origin) {
        return origins.allows(origin, host, secure);
    }

    /** Whether the policy refuses this {@code Origin} only because its scheme is not the connection's. */
    boolean refusesOnlyForTheScheme(String origin) {
        return origins.refusesOnlyForTheScheme(origin, host, secure);
    }

    /** Leaves what {@link #newInstance} created so far to the application, which may share it between connections. */
    void leaveInstances() {
        created.clear();
    }

    /**
     * Destroys what {@link #newInstance} created, the last one first: with the connection, or with a handshake that
     * opens none. One that fails is logged and the others are destroyed. Nothing is destroyed twice.
     */
    void destroyInstances() {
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

    /**
     * A new instance of an endpoint, an encoder or a decoder from the web application's component factory.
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
}
