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
package io.vidocq.runtime.extensions.jakartaee.foy;

import io.vidocq.jakartaee.foy.chappe.FoyChappeBoot;
import io.vidocq.jakartaee.foy.spi.security.IdentityStore;
import io.vidocq.runtime.spi.config.VidocqConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ServletSecurityTest {

    /** A servlet, so that Foy has something to deploy. */
    public static class Nothing extends jakarta.servlet.http.HttpServlet {
    }

    @Test
    void nothingConfiguredKeepsFoysDefaults() {
        ServletSecurity security = ServletSecurity.from(FoyExtensionTest.config(Map.of()));

        assertTrue(security.users().isEmpty());
        assertTrue(security.confidentialPort().isEmpty());
        assertTrue(security.rotateSessionIdOnLogin().isEmpty());
        assertTrue(security.formLoginOriginCheck().isEmpty());
    }

    /** BUG-20261219-52: the key turns the origin check of the login action off, through Foy's init parameter. */
    @Test
    void theLoginOriginCheckKeyReachesFoy() throws Exception {
        ServletSecurity security = ServletSecurity.from(FoyExtensionTest.config(Map.of(
                "vidocq.servlet.form-login-origin-check", " FALSE ")));
        assertEquals(Optional.of(false), security.formLoginOriginCheck());

        FoyChappeBoot.Builder builder = FoyChappeBoot.builder().contextPath("/")
                .classLoader(ServletSecurityTest.class.getClassLoader()).discoverPluggability(false)
                .webXml(new java.io.ByteArrayInputStream("""
                        <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
                          <servlet><servlet-name>s</servlet-name><servlet-class>%s</servlet-class></servlet>
                        </web-app>""".formatted(Nothing.class.getName())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        security.applyTo(builder, Optional.empty(), () -> -1);
        try (var mounted = builder.build().orElseThrow()) {
            assertEquals("false", mounted.servletContext()
                    .getInitParameter("io.vidocq.foy.security.form-login-origin-check"));
        }
    }

    @Test
    void aBadLoginOriginCheckFlagNamesItsKey() {
        VidocqConfig config = FoyExtensionTest.config(Map.of("vidocq.servlet.form-login-origin-check", "maybe"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ServletSecurity.from(config));

        assertTrue(e.getMessage().contains("vidocq.servlet.form-login-origin-check"), e.getMessage());
    }

    @Test
    void readsUsersWithTheirRoles() {
        ServletSecurity security = ServletSecurity.from(FoyExtensionTest.config(Map.of(
                "vidocq.servlet.users.alice.password", "s3cret,with,commas",
                "vidocq.servlet.users.alice.roles", "admin, user",
                "vidocq.servlet.users.bob.password", "pw")));

        assertEquals(List.of("alice", "bob"), security.users().stream().map(ServletSecurity.User::name).toList());
        ServletSecurity.User alice = security.users().getFirst();
        assertEquals("s3cret,with,commas", new String(alice.password()));
        assertEquals(List.of("admin", "user"), alice.roles());
        assertEquals(List.of(), security.users().get(1).roles());
    }

    @Test
    void aUserWithoutPasswordIsRefused() {
        VidocqConfig config = FoyExtensionTest.config(Map.of("vidocq.servlet.users.carol.roles", "admin"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ServletSecurity.from(config));

        assertTrue(e.getMessage().contains("vidocq.servlet.users.carol.password"), e.getMessage());
    }

    @Test
    void anUnknownUserPropertyIsRefused() {
        VidocqConfig config = FoyExtensionTest.config(Map.of(
                "vidocq.servlet.users.dave.password", "pw", "vidocq.servlet.users.dave.role", "admin"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ServletSecurity.from(config));

        assertTrue(e.getMessage().contains("vidocq.servlet.users.dave.role"), e.getMessage());
    }

    @Test
    void readsTheConfidentialPortAndTheSessionIdRotation() {
        ServletSecurity security = ServletSecurity.from(FoyExtensionTest.config(Map.of(
                "vidocq.servlet.confidential-port", "8443",
                "vidocq.servlet.rotate-session-id-on-login", "false")));

        assertEquals(8443, security.confidentialPort().getAsInt());
        assertEquals(Optional.of(false), security.rotateSessionIdOnLogin());
    }

    @Test
    void aBadConfidentialPortNamesItsKey() {
        VidocqConfig config = FoyExtensionTest.config(Map.of("vidocq.servlet.confidential-port", "https"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ServletSecurity.from(config));

        assertTrue(e.getMessage().contains("vidocq.servlet.confidential-port"), e.getMessage());
    }

    @Test
    void aBadRotationFlagNamesItsKey() {
        VidocqConfig config = FoyExtensionTest.config(Map.of("vidocq.servlet.rotate-session-id-on-login", "maybe"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ServletSecurity.from(config));

        assertTrue(e.getMessage().contains("vidocq.servlet.rotate-session-id-on-login"), e.getMessage());
    }

    @Test
    void anIdentityStoreBeanAndConfiguredUsersAreExclusive() {
        ServletSecurity security = ServletSecurity.from(FoyExtensionTest.config(Map.of(
                "vidocq.servlet.users.alice.password", "pw")));

        FoyChappeBoot.Builder builder = FoyChappeBoot.builder();
        Optional<IdentityStore> bean = Optional.of(IdentityStore.none());
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> security.applyTo(builder, bean, () -> -1));

        assertTrue(e.getMessage().contains("IdentityStore bean"), e.getMessage());
        assertTrue(e.getMessage().contains("vidocq.servlet.users"), e.getMessage());
    }

    @Test
    void anOutOfRangeConfidentialPortNamesItsKey() {
        ServletSecurity security = ServletSecurity.from(FoyExtensionTest.config(Map.of(
                "vidocq.servlet.confidential-port", "70000")));

        FoyChappeBoot.Builder builder = FoyChappeBoot.builder();
        Optional<IdentityStore> noBean = Optional.empty();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> security.applyTo(builder, noBean, () -> -1));

        assertTrue(e.getMessage().contains("vidocq.servlet.confidential-port"), e.getMessage());
    }

    @Test
    void aUserComparesItsPasswordByContentAndNeverPrintsIt() {
        var alice = new ServletSecurity.User("alice", "secret".toCharArray(), List.of("cook"));
        var same = new ServletSecurity.User("alice", "secret".toCharArray(), List.of("cook"));
        var other = new ServletSecurity.User("alice", "other".toCharArray(), List.of("cook"));

        assertEquals(alice, same);
        assertEquals(alice.hashCode(), same.hashCode());
        assertNotEquals(alice, other);
        assertNotEquals(alice, new ServletSecurity.User("bob", "secret".toCharArray(), List.of("cook")));
        assertNotEquals(alice, new ServletSecurity.User("alice", "secret".toCharArray(), List.of("waiter")));
        assertFalse(alice.toString().contains("secret"), alice.toString());
        assertTrue(alice.toString().contains("alice") && alice.toString().contains("cook"), alice.toString());
    }
    @Test
    void readsCertificateUsersBySubject() {
        ServletSecurity security = ServletSecurity.from(FoyExtensionTest.config(Map.of(
                "vidocq.servlet.users.billing.subject-dn", "CN=billing, O=Partner Corp, C=FR",
                "vidocq.servlet.users.billing.roles", "partner",
                "vidocq.servlet.users.ops.password", "pw",
                "vidocq.servlet.users.ops.subject-dn", "CN=ops, O=Vidocq")));

        ServletSecurity.User billing = security.users().getFirst();
        assertEquals("CN=billing, O=Partner Corp, C=FR", billing.subjectDn());
        assertNull(billing.password(), "a certificate user needs no password");
        assertEquals(List.of("partner"), billing.roles());
        ServletSecurity.User ops = security.users().get(1);
        assertEquals("CN=ops, O=Vidocq", ops.subjectDn());
        assertEquals("pw", new String(ops.password()));
    }

    @Test
    void aUserWithNeitherPasswordNorSubjectNamesBothKeys() {
        VidocqConfig config = FoyExtensionTest.config(Map.of("vidocq.servlet.users.erin.roles", "admin"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ServletSecurity.from(config));

        assertTrue(e.getMessage().contains("vidocq.servlet.users.erin.password"), e.getMessage());
        assertTrue(e.getMessage().contains("vidocq.servlet.users.erin.subject-dn"), e.getMessage());
    }

    @Test
    void aMalformedSubjectNamesItsKey() {
        ServletSecurity security = ServletSecurity.from(FoyExtensionTest.config(Map.of(
                "vidocq.servlet.users.frank.subject-dn", "not a distinguished name")));

        FoyChappeBoot.Builder builder = FoyChappeBoot.builder();
        Optional<IdentityStore> noBean = Optional.empty();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> security.applyTo(builder, noBean, () -> -1));

        assertTrue(e.getMessage().contains("vidocq.servlet.users.frank.subject-dn"), e.getMessage());
    }

    @Test
    void aCertificateUserIsHandedToFoy() {
        ServletSecurity security = ServletSecurity.from(FoyExtensionTest.config(Map.of(
                "vidocq.servlet.users.billing.subject-dn", "CN=billing, O=Partner Corp",
                "vidocq.servlet.users.billing.roles", "partner")));
        FoyChappeBoot.Builder builder = FoyChappeBoot.builder();

        security.applyTo(builder, Optional.empty(), () -> -1);

        // Foy refuses a subject declared twice: the first declaration went through.
        assertThrows(IllegalArgumentException.class, () -> builder.certificateUser("CN=billing, O=Partner Corp"));
    }

    @Test
    void aCertificateUserComparesItsSubject() {
        var billing = new ServletSecurity.User("billing", null, List.of("partner"), "CN=billing");

        assertEquals(billing, new ServletSecurity.User("billing", null, List.of("partner"), "CN=billing"));
        assertEquals(billing.hashCode(),
                new ServletSecurity.User("billing", null, List.of("partner"), "CN=billing").hashCode());
        assertNotEquals(billing, new ServletSecurity.User("billing", null, List.of("partner"), "CN=other"));
        assertTrue(billing.toString().contains("CN=billing"), billing.toString());
    }
}
