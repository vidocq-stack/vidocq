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
package io.vidocq.jakartaee.cassini.internal.runtime;

import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.ext.RuntimeDelegate;
import jakarta.ws.rs.ext.RuntimeDelegate.HeaderDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code Set-Cookie} serializer dropped the {@code SameSite} and {@code Expires} attributes an application sets
 * on a {@code NewCookie}, and wrote values and attributes without validation: a {@code ;} in data added attributes,
 * since a user agent splits {@code Set-Cookie} on {@code ;} whatever the quotes (RFC 6265 §5.2;
 * vidocq-security-scans#129, scan findings {@code 20261203-F14} and {@code F34}). Both attributes are now written and
 * read back, and a name that is no token, or a {@code ;} or a control character in a value or an attribute, is refused.
 */
class SetCookieHeaderTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    private static final Date EXPIRY = Date.from(Instant.parse("2026-12-14T10:00:00Z"));

    private final CassiniRuntimeDelegate delegate = new CassiniRuntimeDelegate();
    private final HeaderDelegate<NewCookie> setCookie = delegate.createHeaderDelegate(NewCookie.class);
    private final HeaderDelegate<Cookie> cookie = delegate.createHeaderDelegate(Cookie.class);

    @Test
    void sameSiteAndExpiresAreWritten() {
        NewCookie c = new NewCookie.Builder("s").value("v").sameSite(NewCookie.SameSite.STRICT).expiry(EXPIRY)
                .version(0).build();
        String header = setCookie.toString(c);
        assertTrue(header.contains(";SameSite=Strict"), header);
        assertTrue(header.contains(";Expires=Mon, 14 Dec 2026 10:00:00 GMT"), header);
        assertEquals("Lax", sameSite(NewCookie.SameSite.LAX));
        assertEquals("None", sameSite(NewCookie.SameSite.NONE));
    }

    private String sameSite(NewCookie.SameSite value) {
        String header = setCookie.toString(new NewCookie.Builder("s").value("v").sameSite(value).build());
        return header.substring(header.indexOf("SameSite=") + "SameSite=".length());
    }

    @Test
    void sameSiteAndExpiresAreReadBack() {
        NewCookie c = setCookie.fromString("s=v; Path=/; Expires=Mon, 14 Dec 2026 10:00:00 GMT; SameSite=lax");
        assertEquals(NewCookie.SameSite.LAX, c.getSameSite());
        assertEquals(EXPIRY, c.getExpiry());
        NewCookie back = setCookie.fromString(setCookie.toString(c));
        assertEquals(NewCookie.SameSite.LAX, back.getSameSite());
        assertEquals(EXPIRY, back.getExpiry());
    }

    @ParameterizedTest
    @ValueSource(strings = {"x;Domain=evil.example", "x\r\nSet-Cookie: a=b", "x\u0000", "a b;Max-Age=0"})
    void aValueThatWouldAddAttributesIsRefused(String value) {
        NewCookie c = new NewCookie.Builder("s").value(value).build();
        assertThrows(IllegalArgumentException.class, () -> setCookie.toString(c));
        Cookie sent = new Cookie.Builder("s").value(value).build();
        assertThrows(IllegalArgumentException.class, () -> cookie.toString(sent));
    }

    @ParameterizedTest
    @ValueSource(strings = {"path", "domain", "comment"})
    void anAttributeThatWouldAddAttributesIsRefused(String attribute) {
        NewCookie c = switch (attribute) {
            case "path" -> new NewCookie.Builder("s").value("v").path("/a;HttpOnly").build();
            case "domain" -> new NewCookie.Builder("s").value("v").domain("example.org;Path=/").build();
            default -> new NewCookie.Builder("s").value("v").comment("c;SameSite=None").build();
        };
        assertThrows(IllegalArgumentException.class, () -> setCookie.toString(c));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a b", "a;b", "a=b", "a,b", "", "a\tb"})
    void aNameThatIsNoTokenIsRefused(String name) {
        NewCookie c = new NewCookie.Builder(name).value("v").build();
        assertThrows(IllegalArgumentException.class, () -> setCookie.toString(c));
    }

    @Test
    void aValueWithASpaceOrACommaIsStillQuoted() {
        assertEquals("s=\"a b\"", setCookie.toString(new NewCookie.Builder("s").value("a b").version(0).build()));
        assertEquals("s=\"a,b\"", setCookie.toString(new NewCookie.Builder("s").value("a,b").version(0).build()));
    }
}
