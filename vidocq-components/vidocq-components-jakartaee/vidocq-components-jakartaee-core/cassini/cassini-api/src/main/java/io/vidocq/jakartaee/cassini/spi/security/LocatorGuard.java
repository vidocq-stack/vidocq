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
package io.vidocq.jakartaee.cassini.spi.security;

import jakarta.ws.rs.core.SecurityContext;

import java.lang.reflect.Method;

/**
 * Checks a sub-resource locator before Cassini runs it (Jakarta REST 4.0 §3.4.1): for the first locator of a chain,
 * before the root resource is even created; for each next one, before it is called on the object the previous one
 * returned. A security brick implements it with the rules it applies to resource methods, so that a constraint on a root
 * class or on a locator ({@code @RolesAllowed}, {@code @DenyAll}) is enforced before the locator runs, as an
 * interceptor-based server does (vidocq-security-scans#344, F201). Only the final resource method went through the
 * filters the dynamic features bind, after the locators ran.
 *
 * <p>Found by {@link java.util.ServiceLoader} when the stack is built (module path:
 * {@code provides io.vidocq.jakartaee.cassini.spi.security.LocatorGuard with ...}; class path: {@code META-INF/services}), so that
 * a brick that also runs on another Jakarta REST implementation does not depend on Cassini at run time.</p>
 */
public interface LocatorGuard {

    /**
     * Refuses the request, by throwing, when the caller may not reach {@code locator}.
     *
     * @param resourceClass   the class of the object the locator is called on: the root resource class for the first
     *                        locator of a chain, else the class of the object the previous locator returned
     * @param locator         the sub-resource locator about to run
     * @param securityContext the security context of the request, as the pre-matching filters left it
     * @throws jakarta.ws.rs.WebApplicationException with the response to send instead ({@code 401}, {@code 403}); the
     *         exception mappers and the global response filters process it
     */
    void beforeLocator(Class<?> resourceClass, Method locator, SecurityContext securityContext);
}
