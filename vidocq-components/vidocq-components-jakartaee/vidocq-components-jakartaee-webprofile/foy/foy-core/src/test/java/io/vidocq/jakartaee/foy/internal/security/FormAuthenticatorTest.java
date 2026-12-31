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
package io.vidocq.jakartaee.foy.internal.security;

import io.vidocq.jakartaee.foy.spi.security.RequestAuthentication;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FormAuthenticatorTest {

    @Test
    void safeTargetKeepsContextPaths() {
        assertEquals("/app/secure/page?x=1", FormAuthenticator.safeTarget("/app/secure/page?x=1", "/app"));
        assertEquals("/secure", FormAuthenticator.safeTarget("/secure", ""));
    }

    @Test
    void safeTargetRefusesForeignTargets() {
        for (String bad : new String[] {null, "http://evil.example/", "//evil.example/x", "/other/x", "/app\\x",
                "/app/x\r\nSet-Cookie: a=b", "/appx"}) {
            assertEquals("/app/", FormAuthenticator.safeTarget(bad, "/app"), String.valueOf(bad));
        }
        assertEquals("/", FormAuthenticator.safeTarget("//evil.example", ""));
    }

    @Test
    void loginActionIsAnySegmentNamedJSecurityCheck() {
        var form = new FormAuthenticator(SecureApp.USERS, "/login", "/error");
        assertTrue(form.isLoginAction("/j_security_check"));
        assertTrue(form.isLoginAction("/sub/j_security_check"));
        assertFalse(form.isLoginAction("/j_security_check2"));
        assertFalse(form.isLoginAction("/xj_security_check"));
    }

    /**
     * BUG-20261214-27: the login form is read before the session access begins, for the container's FORM mechanism
     * and for a runtime that owns authentication (Jakarta Security's FORM answers at {@code j_security_check} too),
     * never when a confidential constraint refuses the plain request (its credentials stay unread).
     */
    @Test
    void theLoginFormIsReadFirstOnlyAtALoginActionThatAMechanismAnswers() {
        var settings = SecuritySettings.DEFAULTS.withIdentityStore(SecureApp.USERS);
        var form = new WebSecurity(ConstraintTable.EMPTY, new FormAuthenticator(SecureApp.USERS, "/login", "/error"),
                settings);
        assertTrue(form.readsLoginFormFirst("/j_security_check", false));
        assertTrue(form.readsLoginFormFirst("/sub/j_security_check", false));
        assertFalse(form.readsLoginFormFirst("/login", false));

        var basic = new WebSecurity(ConstraintTable.EMPTY, new BasicAuthenticator(SecureApp.USERS, "Corp"), settings);
        assertFalse(basic.readsLoginFormFirst("/j_security_check", false));
        var hooked = new WebSecurity(ConstraintTable.EMPTY, new BasicAuthenticator(SecureApp.USERS, "Corp"),
                settings.withRequestAuthentication((req, res, mandatory) -> RequestAuthentication.anonymous()));
        assertTrue(hooked.readsLoginFormFirst("/j_security_check", false));

        var confidential = new WebSecurity(ConstraintTable.builder()
                .descriptor(SecureApp.constraint(List.of("/*"), List.of(), List.of(), null, "CONFIDENTIAL")).build(),
                new FormAuthenticator(SecureApp.USERS, "/login", "/error"), settings);
        assertFalse(confidential.readsLoginFormFirst("/j_security_check", false));
        assertTrue(confidential.readsLoginFormFirst("/j_security_check", true));
        assertFalse(WebSecurity.unconfigured().readsLoginFormFirst("/j_security_check", true));
    }
}
