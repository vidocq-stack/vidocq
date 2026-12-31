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
package io.vidocq.jakartaee.foy.internal.boot;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.internal.LogCapture;
import io.vidocq.jakartaee.foy.internal.TestServerLauncherAccess;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import jakarta.servlet.HttpConstraintElement;
import jakarta.servlet.ServletContainerInitializer;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261210-112: a servlet of a {@code <jsp-file>} or of {@code addJspFile} that no page engine serves answers 500,
 * on its patterns and under its constraint; its URLs no longer fall to another servlet.
 */
class PageWithoutEngineTest {

    private static final ServletSecurityElement DENY =
            new ServletSecurityElement(new HttpConstraintElement(ServletSecurity.EmptyRoleSemantic.DENY));

    private Server server;
    private Deployment deployment;
    private int port;

    @AfterEach
    void tearDown() {
        if (deployment != null) deployment.close();
        if (server != null) server.stop();
    }

    /** The servlet mapped on {@code /}, where the URLs of a page left out used to fall. */
    public static class Root extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest q, HttpServletResponse r) throws IOException {
            r.getWriter().write("root");
        }
    }

    private void deploy(ServletContainerInitializer sci) {
        var model = WebAppModel.builder("/")
                .servlet(new ServletDecl("root", Root.class, Root::new, List.of("/"), Map.of(), Integer.MIN_VALUE,
                        true))
                .servlet(new ServletDecl("page", null, null, List.of("/page"), Map.of(), 1, false, null, null, true,
                        "/page.jsp"))
                .servlet(new ServletDecl("off", null, null, List.of("/off"), Map.of(), 1, false, null, null, false,
                        "/off.jsp"))
                .initializer(sci)
                .build();
        deployment = WebAppDeployer.deploy(model, DeployOptions.defaults(getClass().getClassLoader()));
        var started = TestServerLauncherAccess.start(deployment.handler());
        server = started.server();
        port = started.port();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aDeclaredPageWithoutEngineAnswers500AndIsReported() throws Exception {
        try (var log = LogCapture.of(WebAppDeployer.class.getName())) {
            deploy((classes, ctx) -> { /* nothing added */ });
            var warnings = log.warnings();
            assertTrue(warnings.stream().anyMatch(w -> w.contains("'page'") && w.contains("/page.jsp")),
                    warnings::toString);
            assertTrue(warnings.stream().noneMatch(w -> w.contains("/off.jsp")), "a disabled page is not served");
        }
        assertEquals(500, get("/page").statusCode());
        assertEquals("root", get("/off").body(), "a disabled servlet is never mapped");
        assertEquals("root", get("/other").body());
    }

    @Test
    void theConstraintOfADeclaredPageWithoutEngineHolds() throws Exception {
        deploy((classes, ctx) -> {
            var page = (ServletRegistration.Dynamic) ctx.getServletRegistration("page");
            assertNotNull(page, "the declared page has its registration");
            page.setServletSecurity(DENY);
        });

        assertEquals(403, get("/page").statusCode());
    }

    @Test
    void aPageAddedInCodeWithoutEngineKeepsItsConstraintAndAnswers500() throws Exception {
        try (var log = LogCapture.of(WebAppDeployer.class.getName())) {
            deploy((classes, ctx) -> {
                var guarded = ctx.addJspFile("guarded", "/guarded.jsp");
                guarded.addMapping("/guarded/*");
                guarded.setServletSecurity(DENY);
                ctx.addJspFile("open", "/open.jsp").addMapping("/open");
            });
            var warnings = log.warnings();
            assertTrue(warnings.stream().anyMatch(w -> w.contains("guarded") && w.contains("/guarded.jsp")),
                    warnings::toString);
        }
        assertEquals(403, get("/guarded/x").statusCode());
        assertEquals(500, get("/open").statusCode());
    }
}
