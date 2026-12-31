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
package io.vidocq.jakartaee.kerckhoffs.cdi;

import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Instance;
import jakarta.security.enterprise.identitystore.IdentityStoreHandler;

/**
 * Lends a bean of an {@link Instance} for one call. The bean is resolved through a handle, and a {@code @Dependent}
 * one is destroyed when the call ends, however it ends: {@code Instance.get()} would keep it in the container for as
 * long as the instance lives. A bean of another scope is shared, and left as it is.
 */
final class DependentInstances {

    private static final System.Logger LOG = System.getLogger(DependentInstances.class.getName());

    /** A call that uses the lent bean. */
    @FunctionalInterface
    interface Call<T, R, X extends Exception> {
        R apply(T bean) throws X;
    }

    private DependentInstances() {
    }

    /**
     * Calls {@code call} with the bean of {@code instance}, then releases it.
     *
     * @param instance where the bean is found
     * @param call     what is done with it
     * @return what the call answered
     * @throws X what the call threw
     */
    static <T, R, X extends Exception> R with(Instance<T> instance, Call<T, R, X> call) throws X {
        Instance.Handle<T> handle = instance.getHandle();
        try {
            return call.apply(handle.get());
        } finally {
            release(handle);
        }
    }

    /**
     * An identity store handler that lends the one of {@code lookup} for each validation.
     *
     * @param lookup where the application's handler is found
     * @return the handler to give to a mechanism
     */
    static IdentityStoreHandler identityStoreHandler(Instance<Object> lookup) {
        Instance<IdentityStoreHandler> handlers = lookup.select(IdentityStoreHandler.class);
        return credential -> with(handlers, handler -> handler.validate(credential));
    }

    /**
     * Destroys a {@code @Dependent} instance; a handle's destroy would also end a shared one. A failure to destroy is
     * logged, never thrown: it must not hide the outcome of the call.
     */
    static void release(Instance.Handle<?> handle) {
        if (handle.getBean().getScope() != Dependent.class) {
            return;
        }
        try {
            handle.destroy();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "A dependent bean could not be destroyed after its use", e);
        }
    }
}
