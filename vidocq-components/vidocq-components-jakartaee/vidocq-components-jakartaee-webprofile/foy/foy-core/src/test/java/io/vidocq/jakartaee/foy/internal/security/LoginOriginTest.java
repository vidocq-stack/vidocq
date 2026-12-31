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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** BUG-20261219-52: which login posts the origin check refuses. */
class LoginOriginTest {

    private static boolean refuses(String fetchSite, String origin) {
        return LoginOrigin.refuses(fetchSite, origin, "https", "app.example", 443);
    }

    @Test
    void aCrossSitePostIsRefusedWhateverItsOrigin() {
        assertTrue(refuses("cross-site", null));
        assertTrue(refuses("Cross-Site", "https://app.example"));
        assertTrue(refuses("cross-site", "null"));
    }

    @Test
    void theOtherFetchSitesPass() {
        assertFalse(refuses("same-origin", null));
        assertFalse(refuses("same-site", null));
        assertFalse(refuses("none", null));
    }

    @Test
    void aForeignOriginIsRefused() {
        assertTrue(refuses(null, "https://evil.example"));
        assertTrue(refuses("same-site", "https://login.app.example"));
        assertTrue(refuses(null, "http://app.example"), "another scheme");
        assertTrue(refuses(null, "https://app.example:8443"), "another port");
        assertTrue(refuses(null, "https://app.example/"), "not an origin");
        assertTrue(refuses(null, "https://user@app.example"), "not an origin");
        assertTrue(refuses(null, "app.example"), "not an origin");
        assertTrue(refuses(null, "https://app.example:"), "not an origin");
        assertTrue(refuses(null, "https://app.example:x443"), "not an origin");
        assertTrue(refuses(null, "https://app.example:99999"), "not an origin");
        assertTrue(refuses(null, "https://app.example:000443"), "more than five digits");
        assertTrue(refuses(null, ""), "not an origin");
    }

    @Test
    void theServerOriginPasses() {
        assertFalse(refuses(null, "https://app.example"));
        assertFalse(refuses(null, "HTTPS://App.Example:443"));
        assertFalse(refuses("same-origin", "https://app.example"));
        assertFalse(LoginOrigin.refuses(null, "http://127.0.0.1:8080", "http", "127.0.0.1", 8080));
        assertFalse(LoginOrigin.refuses(null, "http://localhost", "http", "localhost", 80));
        assertFalse(LoginOrigin.refuses(null, "http://[::1]:8080", "http", "[::1]", 8080));
        assertTrue(LoginOrigin.refuses(null, "http://[::1", "http", "[::1", 80));
        assertTrue(LoginOrigin.refuses(null, "ftp://files.example", "ftp", "files.example", 21),
                "a scheme without a known default port names none");
    }

    @Test
    void anOriginThatDiffersByItsSchemeOnlyIsToldApart() {
        // A proxy that ends TLS and forwards over plain HTTP without telling Foy.
        assertTrue(LoginOrigin.onlySchemeDiffers("https://app.example", "http", "app.example", 80));
        assertTrue(LoginOrigin.onlySchemeDiffers("https://App.Example:8080", "http", "app.example", 8080));
        assertFalse(LoginOrigin.onlySchemeDiffers("https://app.example:8443", "http", "app.example", 80));
        assertFalse(LoginOrigin.onlySchemeDiffers("https://evil.example", "http", "app.example", 80));
        assertFalse(LoginOrigin.onlySchemeDiffers("http://app.example", "http", "app.example", 80));
        assertFalse(LoginOrigin.onlySchemeDiffers("https://app.example", "http", "app.example", 8080));
        assertFalse(LoginOrigin.onlySchemeDiffers("not an origin", "http", "app.example", 80));
        assertFalse(LoginOrigin.onlySchemeDiffers(null, "http", "app.example", 80));
    }

    @Test
    void aNullOriginPassesUnlessTheFetchIsCrossSite() {
        assertFalse(refuses(null, "null"));
        assertFalse(refuses("same-origin", "null"));
    }

    @Test
    void neitherHeaderPasses() {
        assertFalse(refuses(null, null));
    }

    @Test
    void theParameterIsOnUnlessItSaysFalse() {
        assertTrue(LoginOrigin.checkEnabled(null));
        assertTrue(LoginOrigin.checkEnabled(" "));
        assertTrue(LoginOrigin.checkEnabled("TRUE"));
        assertFalse(LoginOrigin.checkEnabled(" False "));
        var e = assertThrows(IllegalArgumentException.class, () -> LoginOrigin.checkEnabled("maybe\r\n"));
        assertTrue(e.getMessage().contains(LoginOrigin.CHECK_PARAMETER), e.getMessage());
        assertTrue(e.getMessage().contains("maybe\\u000d\\u000a"), e.getMessage());
    }

    @Test
    void aValueQuotedInTheLogIsEscapedAndCut() {
        assertEquals("'a\\u000db'", LoginOrigin.quoted("a\rb"));
        assertEquals("none", LoginOrigin.quoted(null));
        String quoted = LoginOrigin.quoted("x".repeat(500));
        assertTrue(quoted.length() < 100, quoted);
        assertTrue(quoted.endsWith("...'"), quoted);
    }
}
