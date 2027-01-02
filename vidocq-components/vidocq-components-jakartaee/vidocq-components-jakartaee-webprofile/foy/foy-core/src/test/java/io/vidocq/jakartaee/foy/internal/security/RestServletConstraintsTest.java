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

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Jakarta REST servlet matches a resource whether the path ends with a slash or not (Jakarta REST 4.0 section 3.7.2).
 * A security constraint on an exact or an extension url-pattern does not cover the same path with a trailing slash
 * (Servlet 6.1 section 12.2): the constraint is reported when the pattern falls under the mapping of such a servlet.
 */
class RestServletConstraintsTest {

    private static List<String> warnings(List<String> constrained, String... mappings) {
        return RestServletConstraints.trailingSlashWarnings(constrained, "api", List.of(mappings));
    }

    @Test
    void anExactPatternUnderAPrefixMappingIsReported() {
        var found = warnings(List.of("/api/admin/list"), "/api/*");
        assertEquals(1, found.size(), found.toString());
        String message = found.get(0);
        assertTrue(message.contains("'/api/admin/list'"), message);
        assertTrue(message.contains("'api'"), message);
        assertTrue(message.contains("'/api/*'"), message);
        assertTrue(message.contains("trailing slash"), message);
        assertTrue(message.contains("/api/admin/list/"), message);
        assertTrue(message.contains("@RolesAllowed"), message);
        assertTrue(message.contains("prefix"), message);
    }

    @Test
    void anExtensionPatternUnderAPrefixMappingIsReported() {
        var found = warnings(List.of("*.json"), "/api/*");
        assertEquals(1, found.size(), found.toString());
        assertTrue(found.get(0).contains("'*.json'"), found.get(0));
    }

    @Test
    void theRootMappingsTakeEveryExactAndExtensionPattern() {
        assertEquals(2, warnings(List.of("/a/b", "*.xml"), "/*").size());
        assertEquals(2, warnings(List.of("/a/b", "*.xml"), "/").size());
    }

    @Test
    void aPrefixPatternCoversTheTrailingSlashAndIsLeftAlone() {
        assertTrue(warnings(List.of("/api/admin/*", "/api/*", "/"), "/api/*").isEmpty());
    }

    @Test
    void anExactPatternOutsideTheMappingIsLeftAlone() {
        assertTrue(warnings(List.of("/other/page", "/apix"), "/api/*").isEmpty());
    }

    @Test
    void theRootOfThePrefixIsUnderIt() {
        assertEquals(1, warnings(List.of("/api"), "/api/*").size());
    }

    @Test
    void anExactOrExtensionMappingOfTheServletIsLeftAlone() {
        // The servlet of an exact mapping is not reached with a trailing slash at all.
        assertTrue(warnings(List.of("/api/ping", "*.json"), "/api/ping", "*.rest").isEmpty());
    }

    @Test
    void theContextRootPatternIsLeftAlone() {
        assertTrue(warnings(List.of(""), "/*").isEmpty());
    }

    @Test
    void oneLinePerPatternAndServletMapping() {
        assertEquals(2, warnings(List.of("/a/x"), "/a/*", "/*").size());
    }

    @Test
    void aServletIsARestServletByTheNamesTheSpecificationGivesIt() {
        assertTrue(RestServletConstraints.isRestServlet("any", Map.of("jakarta.ws.rs.Application", "com.acme.App")));
        assertTrue(RestServletConstraints.isRestServlet("jakarta.ws.rs.core.Application", Map.of()));
        assertFalse(RestServletConstraints.isRestServlet("any", Map.of("other", "x")));
        assertFalse(RestServletConstraints.isRestServlet("any", Map.of()));
    }
}
