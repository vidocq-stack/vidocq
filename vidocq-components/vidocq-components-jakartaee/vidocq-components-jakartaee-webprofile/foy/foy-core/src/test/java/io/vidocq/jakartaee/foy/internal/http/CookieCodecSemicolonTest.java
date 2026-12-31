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
package io.vidocq.jakartaee.foy.internal.http;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;

import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A {@code ';'} in a cookie's value, path, domain or attribute value would start a new attribute of the
 * {@code Set-Cookie} line (RFC 6265 section 4.1.1): such a cookie is refused, never serialised.
 */
class CookieCodecSemicolonTest {

    private static Cookie cookie(Consumer<Cookie> setup) {
        Cookie c = new Cookie("theme", "dark");
        setup.accept(c);
        return c;
    }

    private static void assertRefused(Cookie c) {
        var e = assertThrows(IllegalArgumentException.class, () -> CookieCodec.checkSerializable(c));
        assertFalse(e.getMessage().contains("Domain=evil"), "the message never echoes the value");
        assertThrows(IllegalArgumentException.class, () -> CookieCodec.serializeSetCookie(c));
    }

    @Test
    void aSemicolonInTheValueIsRefused() {
        assertRefused(cookie(c -> c.setValue("dark; Domain=evil.example; Max-Age=31536000")));
    }

    @Test
    void aSemicolonInThePathIsRefused() {
        assertRefused(cookie(c -> c.setPath("/; Domain=evil.example")));
    }

    @Test
    void aSemicolonInTheDomainIsRefused() {
        assertRefused(cookie(c -> c.setDomain("example.com; Domain=evil.example")));
    }

    @Test
    void aSemicolonInTheSameSiteValueIsRefused() {
        assertRefused(cookie(c -> c.setAttribute("SameSite", "Lax; Domain=evil.example")));
    }

    @Test
    void aSemicolonInACustomAttributeValueIsRefused() {
        assertRefused(cookie(c -> c.setAttribute("Priority", "High; Domain=evil.example")));
    }

    @Test
    void aValueWithoutSemicolonStillSerialisesAsGiven() {
        Cookie c = cookie(x -> x.setValue("\"a b,c\""));
        assertDoesNotThrow(() -> CookieCodec.checkSerializable(c));
        assertEquals("theme=\"a b,c\"", CookieCodec.serializeSetCookie(c));
    }
}
