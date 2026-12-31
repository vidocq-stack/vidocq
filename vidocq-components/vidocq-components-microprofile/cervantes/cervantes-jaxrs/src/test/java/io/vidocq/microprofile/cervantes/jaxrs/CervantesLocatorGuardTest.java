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
package io.vidocq.microprofile.cervantes.jaxrs;

import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.SecurityContext;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * vidocq-security-scans#344 (F201): a class-level {@code @RolesAllowed} on a root resource, and the security annotations
 * of a sub-resource locator, are enforced before the locator runs, with the answers of the method filter.
 */
class CervantesLocatorGuardTest {

    @RolesAllowed("admin")
    static class AdminRoot {
        public Object sub() { return null; }
        @PermitAll public Object open() { return null; }
        @DenyAll public Object closed() { return null; }
    }

    static class OpenRoot {
        public Object sub() { return null; }
        @RolesAllowed("auditor") public Object audited() { return null; }
    }

    private final CervantesLocatorGuard guard = new CervantesLocatorGuard();

    private static SecurityContext caller(String name, String... roles) {
        Set<String> granted = Set.of(roles);
        return new SecurityContext() {
            @Override public Principal getUserPrincipal() { return name == null ? null : () -> name; }
            @Override public boolean isUserInRole(String role) { return granted.contains(role); }
            @Override public boolean isSecure() { return true; }
            @Override public String getAuthenticationScheme() { return name == null ? null : "Bearer"; }
        };
    }

    private int refusal(Class<?> type, String locator, SecurityContext caller) throws NoSuchMethodException {
        var method = type.getMethod(locator);
        return assertThrows(WebApplicationException.class, () -> guard.beforeLocator(type, method, caller))
                .getResponse().getStatus();
    }

    private void allowed(Class<?> type, String locator, SecurityContext caller) throws NoSuchMethodException {
        var method = type.getMethod(locator);
        assertDoesNotThrow(() -> guard.beforeLocator(type, method, caller));
    }

    @Test
    void aClassConstraintOfTheRootCoversItsLocator() throws Exception {
        assertEquals(401, refusal(AdminRoot.class, "sub", caller(null)), "no token");
        assertEquals(403, refusal(AdminRoot.class, "sub", caller("bob", "user")), "no role");
        allowed(AdminRoot.class, "sub", caller("alice", "admin"));
    }

    @Test
    void noTokenIsAskedForWithTheChallengeOfTheMethodFilter() throws Exception {
        var method = AdminRoot.class.getMethod("sub");
        SecurityContext anonymous = caller(null);
        var thrown = assertThrows(WebApplicationException.class,
                () -> guard.beforeLocator(AdminRoot.class, method, anonymous));
        assertNotNull(thrown.getResponse().getHeaderString("WWW-Authenticate"));
    }

    @Test
    void theAnnotationOfTheLocatorWins() throws Exception {
        allowed(AdminRoot.class, "open", caller(null));
        assertEquals(403, refusal(AdminRoot.class, "closed", caller("alice", "admin")));
        assertEquals(401, refusal(OpenRoot.class, "audited", caller(null)));
    }

    @Test
    void anUnannotatedLocatorOfAnUnannotatedClassIsOpen() throws Exception {
        allowed(OpenRoot.class, "sub", caller(null));
    }
}
