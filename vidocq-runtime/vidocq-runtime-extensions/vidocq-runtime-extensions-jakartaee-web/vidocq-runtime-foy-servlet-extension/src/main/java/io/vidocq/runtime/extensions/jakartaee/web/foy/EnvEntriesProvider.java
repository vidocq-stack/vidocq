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
package io.vidocq.runtime.extensions.jakartaee.web.foy;

import io.vidocq.vauban.naming.JndiName;
import io.vidocq.vauban.naming.JndiNameProvider;
import io.vidocq.vauban.naming.Namespace;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;

import java.util.Optional;

/**
 * Answers the {@code java:comp/env} names a deployment declared as {@code <env-entry>} in its descriptor,
 * from the registry the deployment listener filled. Vauban's annotation processor indexes this bean, so the
 * naming service of the running container consults it like the other extensions' providers.
 */
@Dependent
public class EnvEntriesProvider implements JndiNameProvider {

    private static final String ENV = "env/";

    private final Object container;

    /**
     * The provider of the running container.
     *
     * @param container the container's bean manager, which keys its deployments' entries
     */
    @Inject
    public EnvEntriesProvider(BeanManager container) {
        this.container = container;
    }

    EnvEntriesProvider(Object container) {
        this.container = container;
    }

    @Override
    public Optional<Object> lookup(JndiName name) {
        if (name.namespace() != Namespace.COMP || !name.path().startsWith(ENV)) {
            return Optional.empty();
        }
        return EnvEntries.lookup(container, name.path().substring(ENV.length()));
    }
}
