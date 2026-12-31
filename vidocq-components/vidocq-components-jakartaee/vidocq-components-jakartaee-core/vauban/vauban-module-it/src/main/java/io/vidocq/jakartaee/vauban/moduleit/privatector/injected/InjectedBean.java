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
package io.vidocq.jakartaee.vauban.moduleit.privatector.injected;

import io.vidocq.jakartaee.vauban.moduleit.Collaborator;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;

/**
 * The only bean of its package, built through a private {@code @Inject} constructor whose argument the container
 * resolves (vauban#694). The package is neither exported nor opened.
 */
@Dependent
public class InjectedBean {

    private final Collaborator collaborator;

    @Inject
    private InjectedBean(Collaborator collaborator) {
        this.collaborator = collaborator;
    }

    public String greeting() {
        return collaborator.hello();
    }
}
