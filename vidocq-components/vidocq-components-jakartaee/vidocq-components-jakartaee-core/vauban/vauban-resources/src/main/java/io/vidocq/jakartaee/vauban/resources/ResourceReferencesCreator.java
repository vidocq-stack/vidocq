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
package io.vidocq.jakartaee.vauban.resources;

import io.vidocq.jakartaee.vauban.naming.JndiBindings;
import io.vidocq.jakartaee.vauban.naming.JndiTarget;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;

/**
 * The creator of the synthetic {@link JndiBindings} bean that binds the class-level {@code @Resource} references
 * of the deployment: each reference that names a target — {@code lookup()} or {@code mappedName()} — is bound in
 * the component environment as a link to that target, as an application server maps a resource reference.
 *
 * <p>The references travel as parallel {@code String[]} parameters, recorded at build: the extension reads no
 * configuration, and a container that freezes its extensions keeps the parameters with the bean.
 */
public final class ResourceReferencesCreator implements SyntheticBeanCreator<JndiBindings> {

    /** The reference names, in the component environment. */
    public static final String NAMES = "referenceNames";

    /** The target each reference links to. */
    public static final String TARGETS = "referenceTargets";

    @Override
    public JndiBindings create(Instance<Object> lookup, Parameters params) {
        String[] names = params.get(NAMES, String[].class, new String[0]);
        String[] targets = params.get(TARGETS, String[].class, new String[0]);
        return binder -> {
            for (int i = 0; i < names.length; i++) {
                binder.bind(names[i], JndiTarget.link(targets[i]));
            }
        };
    }
}
