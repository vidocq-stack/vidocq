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
package io.vidocq.jakartaee.foy.internal.session;

import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import jakarta.servlet.SessionCookieConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The session cookie's path, domain and attribute values are refused when they hold a {@code ';'} or a
 * line break, at the setter: emitted, they would add attributes to every session cookie, and refused
 * only when the cookie is serialised, they would fail every response that carries one.
 */
class SessionCookieConfigSemicolonTest {

    private static SessionCookieConfig config() {
        return new VidocqServletContext("/ctx").getSessionCookieConfig();
    }

    @Test
    void aSemicolonInThePathIsRefused() {
        SessionCookieConfig c = config();
        assertThrows(IllegalArgumentException.class, () -> c.setPath("/; Domain=evil.example"));
        assertThrows(IllegalArgumentException.class, () -> c.setAttribute("Path", "/; Secure"));
    }

    @Test
    void aSemicolonInTheDomainIsRefused() {
        SessionCookieConfig c = config();
        assertThrows(IllegalArgumentException.class, () -> c.setDomain("example.com; Path=/"));
        assertThrows(IllegalArgumentException.class, () -> c.setAttribute("Domain", "a; b"));
    }

    @Test
    void aSemicolonOrALineBreakInAnAttributeValueIsRefused() {
        SessionCookieConfig c = config();
        assertThrows(IllegalArgumentException.class, () -> c.setAttribute("SameSite", "Lax; Domain=x"));
        assertThrows(IllegalArgumentException.class, () -> c.setAttribute("Priority", "High\r\nX: y"));
    }

    @Test
    void ordinaryValuesAreAccepted() {
        SessionCookieConfig c = config();
        assertDoesNotThrow(() -> {
            c.setPath("/app");
            c.setDomain("example.com");
            c.setAttribute("SameSite", "Strict");
            c.setAttribute("Partitioned", "");
        });
    }
}
