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
package io.vidocq.foy.internal.boot;

import io.vidocq.chappe.api.Server;
import io.vidocq.foy.internal.boot.WebAppModel.ServletDecl;
import jakarta.servlet.HttpConstraintElement;
import jakarta.servlet.ServletContainerInitializer;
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
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * BUG-20261210-53: a mapping added in code to a declared servlet ({@code getServletRegistration(name).addMapping}) is
 * routed, under that servlet's constraints, and a pattern another servlet took in code is a conflict, as one the
 * descriptor maps is.
 */
class DeclaredServletMappingTest {

    /** What each {@code addMapping} of an initializer answered, by call. */
    static final Map<String, String> ANSWERS = new ConcurrentHashMap<>();

    private Server server;
    private Deployment deployment;
    private int port;

    @AfterEach
    void tearDown() {
        if (deployment != null) deployment.close();
        if (server != null) server.stop();
        ANSWERS.clear();
    }

    /** Answers its own name. */
    public static class Named extends HttpServlet {
        private final String name;

        public Named() {
            this("?");
        }

        Named(String name) {
            this.name = name;
        }

        @Override protected void doGet(HttpServletRequest q, HttpServletResponse r) throws IOException {
            r.getWriter().write(name);
        }
    }

    private void deploy(ServletContainerInitializer sci) {
        var model = WebAppModel.builder("/")
                .servlet(new ServletDecl("a", Named.class, () -> new Named("A"), List.of("/a"), Map.of(),
                        Integer.MIN_VALUE, true))
                .servlet(new ServletDecl("b", Named.class, () -> new Named("B"), List.of("/b"), Map.of(),
                        Integer.MIN_VALUE, true))
                .initializer(sci)
                .build();
        deployment = WebAppDeployer.deploy(model, DeployOptions.defaults(getClass().getClassLoader()));
        var started = io.vidocq.foy.internal.TestServerLauncherAccess.start(deployment.handler());
        server = started.server();
        port = started.port();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aMappingAddedInCodeToADeclaredServletIsRouted() throws Exception {
        deploy((classes, ctx) -> ANSWERS.put("a", String.valueOf(
                ctx.getServletRegistration("a").addMapping("/added", "/more/*"))));

        assertEquals("[]", ANSWERS.get("a"), "no conflict");
        assertEquals("A", get("/added").body());
        assertEquals("A", get("/more/x").body());
        assertEquals("A", get("/a").body(), "the declared mapping still routes");
        assertEquals("B", get("/b").body());
    }

    @Test
    void aPatternAnotherDeclaredServletTookInCodeIsAConflict() throws Exception {
        deploy((classes, ctx) -> {
            ANSWERS.put("a", String.valueOf(ctx.getServletRegistration("a").addMapping("/shared")));
            ANSWERS.put("b", String.valueOf(ctx.getServletRegistration("b").addMapping("/shared", "/b2")));
            ANSWERS.put("dynamic", String.valueOf(ctx.addServlet("d", new Named("D")).addMapping("/shared")));
        });

        assertEquals("[]", ANSWERS.get("a"));
        assertEquals("[/shared]", ANSWERS.get("b"), "all or nothing: /b2 is not added either");
        assertEquals("[/shared]", ANSWERS.get("dynamic"));
        assertEquals("A", get("/shared").body());
        assertEquals(404, get("/b2").statusCode());
        assertEquals(List.of("/b"), List.copyOf(deployment.servletContext().getServletRegistration("b").getMappings()));
    }

    @Test
    void aPatternADynamicServletTookIsAConflictForADeclaredOne() throws Exception {
        deploy((classes, ctx) -> {
            ANSWERS.put("dynamic", String.valueOf(ctx.addServlet("d", new Named("D")).addMapping("/d")));
            ANSWERS.put("a", String.valueOf(ctx.getServletRegistration("a").addMapping("/d")));
        });

        assertEquals("[]", ANSWERS.get("dynamic"));
        assertEquals("[/d]", ANSWERS.get("a"));
        assertEquals("D", get("/d").body());
    }

    @Test
    void theDeclaredServletsConstraintCoversTheMappingAddedInCode() throws Exception {
        deploy((classes, ctx) -> {
            var registration = (jakarta.servlet.ServletRegistration.Dynamic) ctx.getServletRegistration("a");
            registration.addMapping("/guarded");
            registration.setServletSecurity(new ServletSecurityElement(
                    new HttpConstraintElement(ServletSecurity.EmptyRoleSemantic.DENY)));
        });

        assertEquals(403, get("/guarded").statusCode());
        assertEquals(403, get("/a").statusCode());
        assertEquals(200, get("/b").statusCode());
    }
}
