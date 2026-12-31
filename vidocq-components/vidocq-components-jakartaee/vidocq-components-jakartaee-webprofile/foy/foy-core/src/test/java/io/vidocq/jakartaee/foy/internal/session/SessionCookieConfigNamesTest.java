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

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The names of the session cookie and of its attributes (BUG-20261216-01): attribute names are case-insensitive, as
 * the {@code SessionCookieConfig} Javadoc says, and a name the cookie could not carry is refused at the setter rather
 * than when every response serialises the cookie.
 */
class SessionCookieConfigNamesTest {

    private static VidocqServletContext context() {
        return new VidocqServletContext("/ctx");
    }

    @Test
    void anAttributeIsReadWhateverTheCaseItWasSetIn() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        c.setAttribute("samesite", "Strict");

        assertEquals("Strict", c.getAttribute("SameSite"));
        assertEquals("Strict", c.getAttribute("SAMESITE"));
        assertEquals("Strict", c.getAttributes().get("SameSite"), "the map's keys are case-insensitive");
    }

    @Test
    void aSecondSpellingReplacesTheValueAndKeepsOneEntryNamedAsFirstSet() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        c.setAttribute("samesite", "Lax");
        c.setAttribute("SameSite", "Strict");

        Map<String, String> attributes = c.getAttributes();
        assertEquals(1, attributes.size(), attributes::toString);
        assertEquals(List.of("samesite"), List.copyOf(attributes.keySet()));
        assertEquals("Strict", c.getAttribute("sameSite"));
    }

    @Test
    void aNullValueRemovesTheAttributeWhateverItsCase() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        c.setAttribute("Priority", "High");
        c.setAttribute("PRIORITY", null);

        assertNull(c.getAttribute("Priority"));
        assertTrue(c.getAttributes().isEmpty(), () -> c.getAttributes().toString());
    }

    @Test
    void theAttributesStayReadOnly() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        c.setAttribute("SameSite", "Strict");
        Map<String, String> attributes = c.getAttributes();

        assertThrows(UnsupportedOperationException.class, () -> attributes.put("SameSite", "None"));
    }

    @Test
    void anInvalidCookieNameIsRefusedAtTheSetter() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        for (String name : List.of("", "a b", "a;b", "a,b", "a=b", "a\"b", "a\tb", "a\u0001b", "caf\u00e9")) {
            assertThrows(IllegalArgumentException.class, () -> c.setName(name), name);
            assertThrows(IllegalArgumentException.class, () -> c.setAttribute("Name", name), name);
        }
        assertThrows(IllegalArgumentException.class, () -> c.setName(null));
        assertEquals("JSESSIONID", c.getName(), "a refused name leaves the configured one");
    }

    @Test
    void theRefusalEscapesAndBoundsTheName() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        String name = "x\r\nSet-Cookie: y" + "z".repeat(500);

        String message = assertThrows(IllegalArgumentException.class, () -> c.setName(name)).getMessage();

        assertFalse(message.contains("\r") || message.contains("\n"), message);
        assertTrue(message.contains("\\u000d\\u000a"), message);
        assertTrue(message.length() < 300, message);
    }

    @Test
    void aTokenCookieNameIsAccepted() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        c.setName("APP_SESSION-1");
        assertEquals("APP_SESSION-1", c.getName());
        c.setAttribute("name", "OTHER");
        assertEquals("OTHER", c.getName());
    }

    @Test
    void anInvalidAttributeNameIsRefusedAtTheSetter() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        for (String name : List.of("", "Same Site", "a;b", "a=b", "a\u0001b")) {
            assertThrows(IllegalArgumentException.class, () -> c.setAttribute(name, "x"), name);
        }
        assertTrue(c.getAttributes().isEmpty(), () -> c.getAttributes().toString());
    }

    /**
     * An {@code HttpOnly} attribute is the flag of {@link SessionCookieConfig#isHttpOnly()}: stored as a plain
     * attribute, a {@code true} value reached the cookie as an attribute that turned its {@code HttpOnly} off.
     */
    @Test
    void theHttpOnlyAttributeAndTheSetterAreOneSetting() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        assertNull(c.getAttribute("HttpOnly"), "the container's default is not an attribute");

        c.setAttribute("httponly", "false");
        assertFalse(c.isHttpOnly());
        assertEquals("false", c.getAttribute("HttpOnly"));
        c.setAttribute("HttpOnly", "TRUE");
        assertTrue(c.isHttpOnly());
        c.setHttpOnly(!c.isHttpOnly());
        assertFalse(c.isHttpOnly());
        assertEquals("false", c.getAttribute("HTTPONLY"));
        c.setAttribute("HttpOnly", "");
        assertTrue(c.isHttpOnly(), "an empty value is the flag on, as in a Set-Cookie header");
        assertEquals("true", c.getAttributes().get("httpOnly"));
    }

    @Test
    void anEmptySecureAttributeTurnsTheFlagOn() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        c.setAttribute("secure", "");
        assertTrue(c.isSecure());
        assertEquals("true", c.getAttribute("Secure"));
        c.setAttribute("Secure", "false");
        assertFalse(c.isSecure());
    }

    @Test
    void theDedicatedSettersShowInTheAttributes() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        assertTrue(c.getAttributes().isEmpty(), () -> c.getAttributes().toString());
        c.setDomain("example.com");
        c.setPath("/app");
        c.setMaxAge(60);
        c.setSecure(true);
        c.setHttpOnly(true);
        c.setAttribute("SameSite", "Strict");

        assertEquals(Map.of("Domain", "example.com", "Path", "/app", "Max-Age", "60", "Secure", "true",
                "HttpOnly", "true", "SameSite", "Strict"), Map.copyOf(c.getAttributes()));
        assertEquals("60", c.getAttribute("max-age"));
        assertEquals("/app", c.getAttribute("PATH"));
        assertNull(c.getAttribute("Comment"));
        Map<String, String> attributes = c.getAttributes();
        assertThrows(UnsupportedOperationException.class, () -> attributes.remove("Domain"));

        c.setAttribute("Max-Age", null);
        assertEquals(-1, c.getMaxAge());
        assertNull(c.getAttribute("Max-Age"));
    }

    @Test
    void theRefusalEscapesADoubleQuote() {
        SessionCookieConfig c = context().getSessionCookieConfig();
        String message = assertThrows(IllegalArgumentException.class, () -> c.setName("a\"b")).getMessage();
        assertTrue(message.contains("\"a\\u0022b\""), message);
    }

    @Test
    void anInitialisedContextStillRefusesEveryChangeWithAnIllegalStateException() {
        VidocqServletContext ctx = context();
        SessionCookieConfig c = ctx.getSessionCookieConfig();
        ctx.markInitialized();

        assertThrows(IllegalStateException.class, () -> c.setName("OK"));
        assertThrows(IllegalStateException.class, () -> c.setName("not a name"));
        assertThrows(IllegalStateException.class, () -> c.setAttribute("SameSite", "Strict"));
    }
}
