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
package io.vidocq.kerckhoffs.cdi;

import io.vidocq.kerckhoffs.core.internal.identitystore.DefaultIdentityStoreHandler;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import jakarta.security.enterprise.identitystore.IdentityStore;
import jakarta.security.enterprise.identitystore.IdentityStoreHandler;

import java.util.ArrayList;
import java.util.List;

/**
 * Creates the default handler over every identity store bean, read again at each validation. The stores
 * are resolved through handles, and the {@code @Dependent} ones are destroyed when the validation ends:
 * nothing of a call stays in the container, and calls share no state.
 */
public class IdentityStoreHandlerCreator implements SyntheticBeanCreator<IdentityStoreHandler> {

    private static final System.Logger LOG = System.getLogger(IdentityStoreHandlerCreator.class.getName());

    @Override
    public IdentityStoreHandler create(Instance<Object> lookup, Parameters params) {
        Instance<IdentityStore> stores = lookup.select(IdentityStore.class);
        return new DefaultIdentityStoreHandler(() -> lease(stores));
    }

    private static DefaultIdentityStoreHandler.Lease lease(Instance<IdentityStore> stores) {
        List<Instance.Handle<IdentityStore>> handles = new ArrayList<>();
        List<IdentityStore> resolved = new ArrayList<>();
        boolean leased = false;
        try {
            for (Instance.Handle<IdentityStore> handle : stores.handles()) {
                handles.add(handle);
                resolved.add(handle.get());
            }
            leased = true;
        } finally {
            if (!leased) {
                release(handles, null);
            }
        }
        return new DefaultIdentityStoreHandler.Lease() {
            @Override
            public List<IdentityStore> stores() {
                return resolved;
            }

            @Override
            public void close() {
                release(handles, null);
            }
        };
    }

    /** Destroys the dependent instances only: a handle's destroy would also end a shared instance. */
    private static void release(List<Instance.Handle<IdentityStore>> handles, Throwable failure) {
        for (Instance.Handle<IdentityStore> handle : handles) {
            if (handle.getBean().getScope() != Dependent.class) {
                continue;
            }
            try {
                handle.destroy();
            } catch (RuntimeException e) {
                if (failure != null) {
                    failure.addSuppressed(e);
                } else {
                    LOG.log(System.Logger.Level.WARNING, "An identity store could not be destroyed after a validation", e);
                }
            }
        }
    }
}
