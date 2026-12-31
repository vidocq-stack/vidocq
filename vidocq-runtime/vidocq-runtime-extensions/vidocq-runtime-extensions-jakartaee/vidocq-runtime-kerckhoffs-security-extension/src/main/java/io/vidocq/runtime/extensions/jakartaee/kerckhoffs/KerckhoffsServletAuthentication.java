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
package io.vidocq.runtime.extensions.jakartaee.kerckhoffs;

import io.vidocq.jakartaee.foy.spi.security.AccessControl;
import io.vidocq.jakartaee.foy.spi.security.RequestAuthentication;
import io.vidocq.jakartaee.kerckhoffs.foy.PolicyAccessControl;
import io.vidocq.runtime.extensions.jakartaee.foy.spi.ServletAuthentication;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanism;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanismHandler;

import java.util.Optional;

/**
 * Hands Foy the authentication of an application that has an {@link HttpAuthenticationMechanism} (Jakarta Security
 * 4.0, section 2.5): the bean the application declares, or the one Kerckhoffs registers for its
 * {@code @BasicAuthenticationMechanismDefinition}, {@code @FormAuthenticationMechanismDefinition} or
 * {@code @CustomFormAuthenticationMechanismDefinition}. Without a mechanism the container keeps its own
 * ({@code login-config}).
 *
 * <p>The mechanism is asked of the container for each request, so a request-scoped or dependent bean behaves as the
 * specification says: a {@code @Dependent} one is made for the request and destroyed after it
 * ({@link LentMechanismAuthentication}).
 */
public final class KerckhoffsServletAuthentication implements ServletAuthentication {

    @Override
    public Optional<RequestAuthentication> requestAuthentication(BeanManager beanManager) {
        if (!hasMechanism(beanManager)) {
            return Optional.empty();
        }
        return Optional.of(new LentMechanismAuthentication(beanManager.createInstance()));
    }

    /**
     * The access to web resources is decided by the {@code Policy} of Jakarta Authorization wherever Kerckhoffs
     * authenticates: the default policy answers with the security constraints, a policy the application sets decides in
     * its place.
     */
    @Override
    public Optional<AccessControl> accessControl(BeanManager beanManager) {
        return hasMechanism(beanManager) ? Optional.of(new PolicyAccessControl()) : Optional.empty();
    }

    private static boolean hasMechanism(BeanManager beanManager) {
        return beanManager != null && (!beanManager.getBeans(HttpAuthenticationMechanism.class).isEmpty()
                || !beanManager.getBeans(HttpAuthenticationMechanismHandler.class).isEmpty());
    }
}
