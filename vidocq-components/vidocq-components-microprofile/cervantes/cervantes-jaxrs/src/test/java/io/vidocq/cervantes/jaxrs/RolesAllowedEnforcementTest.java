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
package io.vidocq.cervantes.jaxrs;

import io.vidocq.cervantes.jaxrs.CassiniTestDoubles.CapturingFeatureContext;
import io.vidocq.cervantes.jaxrs.CassiniTestDoubles.FakeRequestContext;
import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.SecurityContext;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Application of {@code @RolesAllowed}/{@code @PermitAll}/{@code @DenyAll} (MicroProfile JWT 2.2 §1.1):
 * method-over-class precedence and 200/401/403 status codes.
 */
class RolesAllowedEnforcementTest {

    // --- test resources ---

    static class OpenResource {
        @RolesAllowed("admin") public void adminOnly() { /* stub: only its security annotations are read */ }
        @PermitAll public void open() { /* stub: only its security annotations are read */ }
        @DenyAll public void forbidden() { /* stub: only its security annotations are read */ }
        public void unannotated() { /* stub: only its security annotations are read */ }
    }

    @RolesAllowed("user")
    static class SecuredResource {
        public void inherited() { /* stub: only its security annotations are read */ }
        @PermitAll public void openMethod() { /* stub: only its security annotations are read */ }
        @RolesAllowed("admin") public void elevated() { /* stub: only its security annotations are read */ }
    }

    /**
     * Jakarta REST 4.0 §3.6: the JAX-RS annotations of a resource method may live on the interface or superclass
     * method it implements. Cassini then hands the feature the implementation (vidocq-security-scans#96), and a
     * security annotation on the inherited declaration must still count.
     */
    interface SecuredApi {
        @RolesAllowed("admin") void adminOnly();
        @DenyAll void forbidden();
        @RolesAllowed("admin") void reopened();
        void implementationOnly();
    }

    static class SecuredApiResource implements SecuredApi {
        @Override public void adminOnly() { /* stub: only its security annotations are read */ }
        @Override public void forbidden() { /* stub: only its security annotations are read */ }
        @Override @PermitAll public void reopened() { /* stub: only its security annotations are read */ }
        @Override @RolesAllowed("auditor") public void implementationOnly() { /* stub: only its security annotations are read */ }
    }

    abstract static class CrudBase {
        @DenyAll public abstract void delete();
    }

    static class CrudResource extends CrudBase {
        @Override public void delete() { /* stub: only its security annotations are read */ }
    }

    // --- helpers ---

    private static ContainerRequestFilter filterFor(Class<?> clazz, String method) throws Exception {
        CapturingFeatureContext ctx = new CapturingFeatureContext();
        new RolesAllowedDynamicFeature()
                .configure(CassiniTestDoubles.resourceInfo(clazz, clazz.getMethod(method)), ctx);
        return ctx.registered.isEmpty() ? null : (ContainerRequestFilter) ctx.registered.get(0);
    }

    private static int statusFor(ContainerRequestFilter filter, SecurityContext sc) throws Exception {
        FakeRequestContext rc = new FakeRequestContext();
        if (sc != null) rc.securityContext(sc);
        filter.filter(rc); // ContainerRequestFilter#filter declares throws IOException
        return rc.isAborted() ? rc.abortedStatus() : 200;
    }

    private static SecurityContext user(String name, String... roles) {
        return new JwtSecurityContext(CassiniTestDoubles.token(name, Set.of(roles)), false);
    }

    // --- inherited declaration (Jakarta REST §3.6) ---

    @Test
    void rolesAllowedOnTheInterfaceMethod_appliesToItsImplementation() throws Exception {
        ContainerRequestFilter filter = filterFor(SecuredApiResource.class, "adminOnly");
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "admin")));
        assertEquals(403, statusFor(filter, user("bob", "user")));
        assertEquals(401, statusFor(filter, null));
    }

    @Test
    void denyAllOnTheInterfaceMethod_appliesToItsImplementation() throws Exception {
        ContainerRequestFilter filter = filterFor(SecuredApiResource.class, "forbidden");
        assertNotNull(filter);
        assertEquals(403, statusFor(filter, user("alice", "admin")));
    }

    @Test
    void denyAllOnTheSuperclassMethod_appliesToItsOverride() throws Exception {
        ContainerRequestFilter filter = filterFor(CrudResource.class, "delete");
        assertNotNull(filter);
        assertEquals(403, statusFor(filter, user("alice", "admin")));
    }

    @Test
    void anAnnotationOnTheImplementation_prevailsOverTheInheritedOne() throws Exception {
        assertNull(filterFor(SecuredApiResource.class, "reopened"));
    }

    @Test
    void rolesAllowedOnTheImplementationOnly_applies() throws Exception {
        ContainerRequestFilter filter = filterFor(SecuredApiResource.class, "implementationOnly");
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "auditor")));
        assertEquals(403, statusFor(filter, user("bob", "admin")));
    }

    // --- method level ---

    @Test
    void rolesAllowed_grantsMatchingRole_rejectsOthers() throws Exception {
        ContainerRequestFilter filter = filterFor(OpenResource.class, "adminOnly");
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "admin")));
        assertEquals(403, statusFor(filter, user("bob", "user")));   // authenticated, wrong role
        assertEquals(401, statusFor(filter, null));                   // not authenticated
    }

    @Test
    void permitAll_registersNoFilter() throws Exception {
        assertNull(filterFor(OpenResource.class, "open"));
    }

    @Test
    void denyAll_alwaysForbidden() throws Exception {
        ContainerRequestFilter filter = filterFor(OpenResource.class, "forbidden");
        assertNotNull(filter);
        assertEquals(403, statusFor(filter, user("alice", "admin"))); // even an admin is denied
    }

    @Test
    void unannotatedMethodOnOpenClass_isOpen() throws Exception {
        assertNull(filterFor(OpenResource.class, "unannotated"));
    }

    // --- class precedence ---

    @Test
    void classLevelRolesAllowed_appliesToUnannotatedMethod() throws Exception {
        ContainerRequestFilter filter = filterFor(SecuredResource.class, "inherited");
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "user")));
        assertEquals(403, statusFor(filter, user("bob", "guest")));
    }

    @Test
    void methodPermitAll_overridesClassRolesAllowed() throws Exception {
        assertNull(filterFor(SecuredResource.class, "openMethod"));
    }

    @Test
    void methodRolesAllowed_overridesClassRolesAllowed() throws Exception {
        ContainerRequestFilter filter = filterFor(SecuredResource.class, "elevated");
        assertNotNull(filter);
        assertEquals(200, statusFor(filter, user("alice", "admin")));
        assertEquals(403, statusFor(filter, user("carol", "user"))); // class role "user" is no longer sufficient
    }

    // --- the challenge of a refusal (RFC 6750 §3) ---

    private static String challengeFor(ContainerRequestFilter filter, SecurityContext sc) throws Exception {
        FakeRequestContext rc = new FakeRequestContext().securityContext(sc);
        filter.filter(rc); // ContainerRequestFilter#filter declares throws IOException
        return rc.challenge();
    }

    @Test
    void callerWithoutAToken_isToldTheSchemeAndNoError() throws Exception {
        ContainerRequestFilter filter = filterFor(OpenResource.class, "adminOnly");

        assertEquals("Bearer realm=\"MP-JWT\"", challengeFor(filter, null));
    }

    @Test
    void tokenWithoutTheRole_isToldItsScopeIsInsufficient() throws Exception {
        ContainerRequestFilter filter = filterFor(OpenResource.class, "adminOnly");

        assertEquals("Bearer realm=\"MP-JWT\", error=\"insufficient_scope\"", challengeFor(filter, user("bob", "user")));
    }

    /** No token opens a {@code @DenyAll} method, so none is asked for. */
    @Test
    void denyAll_challengesNobody() throws Exception {
        assertNull(challengeFor(filterFor(OpenResource.class, "forbidden"), user("alice", "admin")));
    }

    /** A caller another mechanism authenticated has no token to replace. */
    @Test
    void callerOfAnotherMechanismWithoutTheRole_isNotChallenged() throws Exception {
        SecurityContext basic = new SecurityContext() {
            @Override public java.security.Principal getUserPrincipal() { return () -> "carol"; }
            @Override public boolean isUserInRole(String role) { return false; }
            @Override public boolean isSecure() { return false; }
            @Override public String getAuthenticationScheme() { return BASIC_AUTH; }
        };

        assertNull(challengeFor(filterFor(OpenResource.class, "adminOnly"), basic));
    }
}
