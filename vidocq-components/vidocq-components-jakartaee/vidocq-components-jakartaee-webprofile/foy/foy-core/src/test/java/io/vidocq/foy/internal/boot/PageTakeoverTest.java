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

import io.vidocq.foy.internal.TestServerLauncherAccess;
import io.vidocq.foy.internal.container.VidocqServletContext;
import io.vidocq.foy.spi.jsp.JspEngine;
import jakarta.servlet.HttpConstraintElement;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * What serves {@code *.jsp} with a page engine once an application registration maps it: the page engine's mappings
 * are the container's, which an application {@code addMapping} takes (BUG-20261210-151), except where the take would
 * lose a constraint or hand the pattern to a servlet that is never served; and a page is never sent as its source.
 */
class PageTakeoverTest {

    private static final String SOURCE = "<% String password = \"s3cr3t\"; %>";

    @TempDir
    Path root;

    /** Serves the files under {@code root} as the application's resources. */
    private record Provider(Path root) implements VidocqServletContext.ResourceProvider {
        @Override
        public Set<String> listPaths(String path) {
            return Set.of();
        }

        @Override
        public InputStream openStream(String path) {
            Path p = root.resolve(path.substring(1));
            try {
                return Files.isRegularFile(p) ? Files.newInputStream(p) : null;
            } catch (IOException _) {
                return null;
            }
        }

        @Override
        public URL toUrl(String path) {
            Path p = root.resolve(path.substring(1));
            try {
                return Files.exists(p) ? p.toUri().toURL() : null;
            } catch (IOException _) {
                return null;
            }
        }
    }

    /** Answers its own name. */
    public static final class Named extends HttpServlet {
        private final String name;

        public Named() {
            this("noarg");
        }

        public Named(String name) {
            this.name = name;
        }

        @Override
        protected void doGet(HttpServletRequest q, HttpServletResponse r) throws IOException {
            r.getWriter().write(name);
        }
    }

    private static JspEngine engine() {
        return (context, layer) -> new JspEngine.Application() {
            @Override public Servlet servlet() { return new Named("engine"); }
            @Override public Servlet servletFor(String path) { return new Named("engine:" + path); }
            @Override public void close() { /* nothing held */ }
        };
    }

    /** Deploys {@code model} with the engine and a page {@code /admin.jsp}; answers the GET of that page. */
    private HttpResponse<String> getAdminPage(WebAppModel model) throws Exception {
        Files.writeString(root.resolve("admin.jsp"), SOURCE);
        try (var deployed = WebAppDeployer.deploy(model, DeployOptions.defaults(getClass().getClassLoader())
                .withResourceProvider(new Provider(root)), ModuleLayer.boot(), engine())) {
            var started = TestServerLauncherAccess.start(deployed.handler());
            try (var _ = started.server()) {
                return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + started.port() + "/admin.jsp")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
            }
        }
    }

    /**
     * A constraint set on the engine's registration covers its patterns: taking one from it would serve those pages
     * without it, so the take is a conflict, as it was before BUG-20261210-151.
     */
    @Test
    void theEnginesPatternsUnderAConstraintStayItsOwn() throws Exception {
        var answers = new ConcurrentHashMap<String, String>();
        var model = WebAppModel.builder("/").securityRoles(List.of("admin"))
                .initializer((types, ctx) -> {
                    var jsp = (ServletRegistration.Dynamic) ctx.getServletRegistration("jsp");
                    jsp.setServletSecurity(new ServletSecurityElement(
                            new HttpConstraintElement(ServletSecurity.TransportGuarantee.NONE, "admin")));
                    answers.put("guard", String.valueOf(ctx.addServlet("guard", new Named("guard"))
                            .addMapping("*.jsp")));
                }).build();

        var response = getAdminPage(model);

        assertEquals("[*.jsp]", answers.get("guard"));
        assertNotEquals(200, response.statusCode(), response::body);
        assertFalse(response.body().contains("s3cr3t"), response::body);
    }

    /**
     * A constraint set on the engine's registration once an application servlet took one of its patterns still
     * covers that pattern: the pages it covered are never served without it.
     */
    @Test
    void aConstraintSetOnTheEngineAfterATakeStillCoversThePattern() throws Exception {
        var answers = new ConcurrentHashMap<String, String>();
        var model = WebAppModel.builder("/").securityRoles(List.of("admin"))
                .initializer((types, ctx) -> {
                    answers.put("guard", String.valueOf(ctx.addServlet("guard", new Named("guard"))
                            .addMapping("*.jsp")));
                    var jsp = (ServletRegistration.Dynamic) ctx.getServletRegistration("jsp");
                    jsp.setServletSecurity(new ServletSecurityElement(
                            new HttpConstraintElement(ServletSecurity.TransportGuarantee.NONE, "admin")));
                }).build();

        var response = getAdminPage(model);

        assertEquals("[]", answers.get("guard"));
        assertNotEquals(200, response.statusCode(), response::body);
        assertFalse(response.body().contains("guard"), response::body);
    }

    /** A disabled servlet is never served: it does not take the engine's patterns, which stay a conflict. */
    @Test
    void aDisabledServletDoesNotTakeTheEnginesPatterns() throws Exception {
        var answers = new ConcurrentHashMap<String, String>();
        var model = WebAppModel.builder("/")
                .servlet(new WebAppModel.ServletDecl("off", Named.class, () -> new Named("off"),
                        List.of("/off"), Map.of(), -1, true, null, null, false))
                .initializer((types, ctx) -> answers.put("off",
                        String.valueOf(ctx.getServletRegistration("off").addMapping("*.jsp"))))
                .build();

        var response = getAdminPage(model);

        assertEquals("[*.jsp]", answers.get("off"));
        assertEquals("engine", response.body(), "the page engine serves the page, never its source");
    }

    /**
     * BUG-20261210-157: a disabled servlet that the descriptor maps on {@code *.jsp} kept the engine off that
     * pattern, and the default servlet sent the page as its source; the engine keeps its pattern.
     */
    @Test
    void aDisabledServletMappedOnThePagesLeavesThemToTheEngine() throws Exception {
        var model = WebAppModel.builder("/")
                .servlet(new WebAppModel.ServletDecl("off", Named.class, () -> new Named("off"),
                        List.of("*.jsp"), Map.of(), -1, true, null, null, false))
                .build();

        var response = getAdminPage(model);

        assertFalse(response.body().contains("s3cr3t"), response::body);
        assertEquals("engine", response.body());
    }

    /**
     * A disabled servlet leaves the engine the patterns the container registers for it, and only those: another
     * pattern it holds stays a conflict for the engine's registration too.
     */
    @Test
    void aDisabledServletLeavesTheEngineOnlyThePagePatterns() throws Exception {
        var answers = new ConcurrentHashMap<String, String>();
        var model = WebAppModel.builder("/")
                .servlet(new WebAppModel.ServletDecl("off", Named.class, () -> new Named("off"),
                        List.of("/off"), Map.of(), -1, true, null, null, false))
                .initializer((types, ctx) -> answers.put("jsp",
                        String.valueOf(ctx.getServletRegistration("jsp").addMapping("/off"))))
                .build();

        getAdminPage(model);

        assertEquals("[/off]", answers.get("jsp"));
    }

    /** Once an application servlet took a pattern, the engine's registration cannot take it back. */
    @Test
    void theEngineCannotTakeBackAPatternTheApplicationTook() throws Exception {
        var answers = new ConcurrentHashMap<String, String>();
        var model = WebAppModel.builder("/")
                .initializer((types, ctx) -> {
                    answers.put("a", String.valueOf(ctx.addServlet("a", new Named("a")).addMapping("*.jsp")));
                    answers.put("jsp", String.valueOf(ctx.getServletRegistration("jsp").addMapping("*.jsp")));
                }).build();

        var response = getAdminPage(model);

        assertEquals("[]", answers.get("a"));
        assertEquals("[*.jsp]", answers.get("jsp"));
        assertEquals("a", response.body());
    }
}
