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
package io.vidocq.microprofile.cyrano.cdi.internal;

import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.spi.Contextual;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.concurrent.atomic.AtomicReference;

/**
 * The headers of the Jakarta REST request being served, held by the request context: they follow the request where the
 * container propagates it, and end with it. Never in a thread local, which a pooled thread would hand to the next
 * caller.
 *
 * <p>A contextual of its own, not a {@code @RequestScoped} bean: Vauban's processor weaves a constructor taking a
 * Vauban type into the class of a normal-scoped bean, and another container, without Vauban's API, skips such a
 * class.</p>
 */
final class InboundHeaders {

    /** One instance: the request context holds one {@link Holder} per {@code Contextual}. */
    private static final Contextual<Holder> OF_REQUEST = new OfRequest();

    /**
     * The map of the request context that last kept it, not a copy: a filter of that context that removes or adds a
     * header is taken into account. Jakarta REST implementations may give the filters bound after the match a context of
     * their own ({@link CyranoInboundHeadersPostMatchingFilter} keeps theirs).
     */
    private static final class Holder {
        private final AtomicReference<MultivaluedMap<String, String>> headers =
                new AtomicReference<>(new MultivaluedHashMap<>());
    }

    private static final class OfRequest implements Contextual<Holder> {

        @Override
        public Holder create(CreationalContext<Holder> context) {
            return new Holder();
        }

        @Override
        public void destroy(Holder holder, CreationalContext<Holder> context) {
            context.release();
        }
    }

    private InboundHeaders() {}

    /** Keeps {@code headers} until the end of the current request; does nothing when no request context is active. */
    static void keep(MultivaluedMap<String, String> headers) {
        try {
            BeanManager beans = CDI.current().getBeanManager();
            beans.getContext(RequestScoped.class)
                    .get(OF_REQUEST, beans.createCreationalContext(OF_REQUEST)).headers.set(headers);
        } catch (IllegalStateException | ContextNotActiveException _) {
            // no container, or no active request context: nothing ties these headers to the calls that follow
        }
    }

    /** The headers of the request being served, empty when there is none. */
    static MultivaluedMap<String, String> current() {
        try {
            Holder kept = CDI.current().getBeanManager().getContext(RequestScoped.class).get(OF_REQUEST);
            return kept == null ? new MultivaluedHashMap<>() : kept.headers.get();
        } catch (IllegalStateException | ContextNotActiveException _) {
            return new MultivaluedHashMap<>(); // no container, or no active request context
        }
    }
}
