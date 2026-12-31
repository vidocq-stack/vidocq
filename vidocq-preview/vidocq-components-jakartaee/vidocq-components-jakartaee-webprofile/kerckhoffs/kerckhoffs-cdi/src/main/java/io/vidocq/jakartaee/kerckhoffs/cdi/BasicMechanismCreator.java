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

import io.vidocq.jakartaee.kerckhoffs.core.internal.mechanism.BasicAuthenticationMechanism;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanism;
import jakarta.security.enterprise.identitystore.IdentityStoreHandler;

/**
 * Creates the BASIC mechanism of a {@code @BasicAuthenticationMechanismDefinition}. The identity store handler is
 * resolved at each validation, and destroyed after it when it is {@code @Dependent}.
 */
public class BasicMechanismCreator implements SyntheticBeanCreator<HttpAuthenticationMechanism> {

    @Override
    public HttpAuthenticationMechanism create(Instance<Object> lookup, Parameters params) {
        IdentityStoreHandler handler = DependentInstances.identityStoreHandler(lookup);
        return new BasicAuthenticationMechanism(params.get("realmName", String.class), () -> handler);
    }
}
