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
package io.vidocq.jakartaee.cassini.internal;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 3986 §2.3 and §6.2.2.2: a percent-encoded unreserved character is the character, and the hex digits of the other
 * escapes are of no case. The router matched the templates on the path as it was sent, so {@code /%61dmin} reached no
 * resource of {@code /admin}, and a component in front that decides on the decoded form (a filter, a constraint)
 * and one that matches the raw one disagreed about which resource a request names.
 */
class UriRouterEscapesTest {

    static class Handlers {
        public void admin() { /* routing fixture: never invoked */ }
        public void byName() { /* routing fixture: never invoked */ }
    }

    private static ResourceMethod make(String template, String methodName) throws Exception {
        Method m = Handlers.class.getDeclaredMethod(methodName);
        return new ResourceMethod(Handlers.class, m, "GET", UriTemplate.compile(template), Set.of(), Set.of());
    }

    private static UriRouter router() throws Exception {
        return new UriRouter(List.of(make("/admin", "admin"), make("/names/{name}", "byName")));
    }

    @Test
    void anEscapedUnreservedCharacterIsTheCharacter() throws Exception {
        assertEquals("admin", router().match("GET", "/%61dmin").orElseThrow().method().javaMethod().getName());
        assertEquals("admin", router().match("GET", "/ad%6Din").orElseThrow().method().javaMethod().getName());
    }

    @Test
    void theOtherEscapesKeepTheirMeaningAndLoseTheCaseOfTheirDigits() throws Exception {
        MatchResult result = router().match("GET", "/names/a%2fb%7e").orElseThrow();

        assertEquals("byName", result.method().javaMethod().getName());
        assertEquals(List.of("a%2Fb~"), result.pathParams().get("name"));
    }

    @Test
    void anEscapedSlashOrReservedCharacterDoesNotBecomeASeparator() throws Exception {
        assertTrue(router().match("GET", "/%2Fadmin").isEmpty());
        assertTrue(router().match("GET", "/admin%2F").isEmpty());
    }
}
