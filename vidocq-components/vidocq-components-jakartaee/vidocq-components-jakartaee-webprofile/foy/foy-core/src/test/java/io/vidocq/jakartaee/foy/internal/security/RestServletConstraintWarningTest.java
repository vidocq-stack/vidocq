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

import io.vidocq.jakartaee.foy.internal.LogCapture;
import io.vidocq.jakartaee.foy.internal.boot.WebAppDeployer;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import jakarta.servlet.http.HttpServlet;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.vidocq.jakartaee.foy.internal.security.SecureApp.constraint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * At deployment, a constraint on an exact or an extension url-pattern that falls under the mapping of a Jakarta REST
 * servlet is reported: it does not cover the path with a trailing slash, which the REST servlet still matches.
 */
class RestServletConstraintWarningTest {

    public static class Rest extends HttpServlet { }

    private static WebAppModel model(Map<String, String> initParams, String servletPattern, String constrained) {
        return WebAppModel.builder("/")
                .servlet(new ServletDecl("api", Rest.class, Rest::new, List.of(servletPattern), initParams, -1, false))
                .securityConstraints(List.of(constraint(List.of(constrained), List.of(), List.of(), List.of("admin"), null)))
                .build();
    }

    private static List<String> deployAndCollect(WebAppModel model) {
        try (var log = LogCapture.of(WebAppDeployer.class.getName())) {
            new SecureApp(model).close();
            return log.warnings();
        }
    }

    @Test
    void anExactConstraintUnderARestServletIsReported() {
        var warnings = deployAndCollect(model(Map.of("jakarta.ws.rs.Application", "com.acme.App"), "/api/*", "/api/admin"));
        assertEquals(1, warnings.stream().filter(w -> w.contains("trailing slash")).count(), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("'/api/admin'") && w.contains("'api'")), warnings.toString());
    }

    @Test
    void anExtensionConstraintUnderARestServletIsReported() {
        var warnings = deployAndCollect(model(Map.of("jakarta.ws.rs.Application", "com.acme.App"), "/api/*", "*.json"));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("'*.json'") && w.contains("trailing slash")), warnings.toString());
    }

    @Test
    void aPrefixConstraintIsNotReported() {
        var warnings = deployAndCollect(model(Map.of("jakarta.ws.rs.Application", "com.acme.App"), "/api/*", "/api/admin/*"));
        assertTrue(warnings.stream().noneMatch(w -> w.contains("trailing slash")), warnings.toString());
    }

    @Test
    void aServletThatIsNoRestServletIsNotConcerned() {
        var warnings = deployAndCollect(model(Map.of(), "/api/*", "/api/admin"));
        assertTrue(warnings.stream().noneMatch(w -> w.contains("trailing slash")), warnings.toString());
    }
}
