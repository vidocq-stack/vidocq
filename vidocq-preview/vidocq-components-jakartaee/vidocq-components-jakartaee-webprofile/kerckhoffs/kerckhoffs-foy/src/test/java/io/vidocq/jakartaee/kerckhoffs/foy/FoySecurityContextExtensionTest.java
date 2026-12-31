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
package io.vidocq.jakartaee.kerckhoffs.foy;

import io.vidocq.jakartaee.foy.spi.security.CurrentRequest;
import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.security.enterprise.SecurityContext;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.security.Principal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The extension makes the security context a bean of the application: injected, it answers for the request served. */
class FoySecurityContextExtensionTest {

    @Test
    void theApplicationCanInjectTheSecurityContext() {
        Principal reza = () -> "reza";
        var request = (HttpServletRequest) Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class},
                (proxy, method, args) -> "getUserPrincipal".equals(method.getName()) ? reza : null);

        try (var container = VaubanContainer.builder().addBeanClass(FoySecurityContextExtension.class).build()) {
            var context = container.select(SecurityContext.class);

            assertNull(context.getCallerPrincipal(), "outside a request there is no caller");
            assertEquals("reza", CurrentRequest.callWhere(() -> request, () -> context.getCallerPrincipal().getName()));
        }
    }

    @Test
    void theApplicationCanInjectThePrincipalOfTheCaller() {
        Principal reza = () -> "reza";
        var request = (HttpServletRequest) Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class},
                (proxy, method, args) -> "getUserPrincipal".equals(method.getName()) ? reza : null);

        try (var container = VaubanContainer.builder().addBeanClass(FoySecurityContextExtension.class).build()) {
            var principal = container.select(Principal.class);

            assertNull(principal.getName(), "outside a request there is no caller");
            assertEquals("reza", CurrentRequest.callWhere(() -> request, principal::getName));
        }
    }
}
