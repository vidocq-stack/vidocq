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

import io.vidocq.jakartaee.foy.internal.TestServerLauncherAccess;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.SecurityConstraintDef;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.WebResourceCollectionDef;
import io.vidocq.jakartaee.foy.spi.jsp.JspEngine;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What serves {@code *.jsp} with a page engine once an application registration maps it: the page engine's mappings
 * are the container's, which an application {@code addMapping} takes (BUG-20261210-151), except where the take would
 * lose a constraint or hand the pattern to a servlet that is never served; and a page is never sent as its source.
 */
class PageTakeoverTest {

    private static final String SOURCE = "<% String password = \"s3cr3t\"; %>";
    private static final String ROOT = "/";
    private static final String PAGES = "*.jsp";
    private static final String JSP = "jsp";
    private static final String ENGINE = "engine";
    private static final String ADMIN = "admin";
    private static final String OFF = "off";
    private static final String GUARD = "guard";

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
            @Override public Servlet servlet() { return new Named(ENGINE); }
            @Override public Servlet servletFor(String path) { return new Named("engine:" + path); }
            @Override public void close() { /* nothing held */ }
        };
    }

    /** Deploys {@code model} with the engine and a page {@code /admin.jsp}; answers the GET of that page. */
    private HttpResponse<String> getAdminPage(WebAppModel model) throws Exception {
        return get(model, "/admin.jsp");
    }

    /** Deploys {@code model} with the engine and a page {@code /admin.jsp}; answers the GET of {@code path}. */
    private HttpResponse<String> get(WebAppModel model, String path) throws Exception {
        Files.writeString(root.resolve("admin.jsp"), SOURCE);
        try (var deployed = deploy(model)) {
            var started = TestServerLauncherAccess.start(deployed.handler());
            try (var _ = started.server()) {
                return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + started.port() + path)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
            }
        }
    }

    private Deployment deploy(WebAppModel model) {
        return WebAppDeployer.deploy(model, DeployOptions.defaults(getClass().getClassLoader())
                .withResourceProvider(new Provider(root)), ModuleLayer.boot(), engine());
    }

    /** Deploys {@code model} with the engine, then undeploys it. */
    private void deployAndClose(WebAppModel model) {
        try (var _ = deploy(model)) {
            // Deployed: nothing more to check than that the deployment went through.
        }
    }

    /** A constraint that only the role {@code admin} passes, for every method. */
    private static ServletSecurityElement adminOnly() {
        return new ServletSecurityElement(new HttpConstraintElement(ServletSecurity.TransportGuarantee.NONE, ADMIN));
    }

    /** A servlet the descriptor declares disabled ({@code <enabled>false</enabled>}) on {@code patterns}. */
    private static WebAppModel.ServletDecl disabled(ServletSecurityElement security, String... patterns) {
        return new WebAppModel.ServletDecl(OFF, Named.class, () -> new Named(OFF), List.of(patterns), Map.of(),
                -1, true, security, null, false);
    }

    /**
     * BUG-20261211-21: a disabled servlet's {@code @ServletSecurity} was never applied, so the pages the engine serves
     * on its pattern were served without it (200).
     */
    @Test
    void theAnnotatedConstraintOfADisabledServletCoversThePagesTheEngineServes() throws Exception {
        var model = WebAppModel.builder(ROOT).securityRoles(List.of(ADMIN))
                .servlet(disabled(adminOnly(), PAGES)).build();

        var response = getAdminPage(model);

        assertNotEquals(200, response.statusCode(), response::body);
        assertFalse(response.body().contains(ENGINE), response::body);
    }

    /** BUG-20261211-21: the same with {@code setServletSecurity} on the disabled servlet's registration. */
    @Test
    void aConstraintSetOnADisabledServletCoversThePagesTheEngineServes() throws Exception {
        var model = WebAppModel.builder(ROOT).securityRoles(List.of(ADMIN))
                .servlet(disabled(null, PAGES))
                .initializer((types, ctx) -> ((ServletRegistration.Dynamic) ctx.getServletRegistration(OFF))
                        .setServletSecurity(adminOnly()))
                .build();

        var response = getAdminPage(model);

        assertNotEquals(200, response.statusCode(), response::body);
        assertFalse(response.body().contains(ENGINE), response::body);
    }

    /**
     * BUG-20261211-21: a disabled servlet's constraint covers its other patterns too, whatever answers them: here the
     * default servlet, which sent the resource under them.
     */
    @Test
    void theConstraintOfADisabledServletCoversItsOtherPatterns() throws Exception {
        Files.createDirectories(root.resolve(ADMIN));
        Files.writeString(root.resolve("admin/report.txt"), "confidential");
        var model = WebAppModel.builder(ROOT).securityRoles(List.of(ADMIN))
                .servlet(disabled(adminOnly(), "/admin/*")).build();

        var response = get(model, "/admin/report.txt");

        assertNotEquals(200, response.statusCode(), response::body);
        assertFalse(response.body().contains("confidential"), response::body);
    }

    /**
     * BUG-20261211-22: a {@code jsp-property-group} pattern is served by the engine, so a constraint set on the
     * {@code jsp} registration covers it, as it does where the container maps the group's patterns to that servlet.
     */
    @Test
    void aConstraintOnTheEngineCoversItsPropertyGroupPatterns() throws Exception {
        var model = WebAppModel.builder(ROOT).securityRoles(List.of(ADMIN))
                .jspConfigDescriptor(propertyGroup("/pages/*"))
                .initializer((types, ctx) -> ((ServletRegistration.Dynamic) ctx.getServletRegistration(JSP))
                        .setServletSecurity(adminOnly()))
                .build();

        var response = get(model, "/pages/admin");

        assertNotEquals(200, response.statusCode(), response::body);
        assertFalse(response.body().contains(ENGINE), response::body);
    }

    /**
     * BUG-20261211-23: two different constraints on one pattern combine into the weaker (an unchecked one lets every
     * request in): the deployment fails rather than pick one.
     */
    @Test
    void twoDifferentConstraintsOnOnePatternFailTheDeployment() {
        var model = WebAppModel.builder(ROOT).securityRoles(List.of(ADMIN))
                .servlet(disabled(adminOnly(), PAGES))
                .initializer((types, ctx) -> ((ServletRegistration.Dynamic) ctx.getServletRegistration(JSP))
                        .setServletSecurity(new ServletSecurityElement()))
                .build();

        var failure = assertThrows(IllegalStateException.class, () -> deployAndClose(model));

        assertTrue(failure.getMessage().contains(PAGES), failure::getMessage);
    }

    /**
     * BUG-20261211-23: a constraint set on the engine after an application servlet with a weaker constraint of its own
     * took the pattern: the take's constraint let every request in.
     */
    @Test
    void aConstraintOnTheEngineAfterATakeByAConstrainedServletFailsTheDeployment() {
        var model = WebAppModel.builder(ROOT).securityRoles(List.of(ADMIN))
                .initializer((types, ctx) -> {
                    var guard = ctx.addServlet(GUARD, new Named(GUARD));
                    guard.addMapping(PAGES);
                    guard.setServletSecurity(new ServletSecurityElement());
                    ((ServletRegistration.Dynamic) ctx.getServletRegistration(JSP)).setServletSecurity(adminOnly());
                }).build();

        var failure = assertThrows(IllegalStateException.class, () -> deployAndClose(model));

        assertTrue(failure.getMessage().contains(GUARD), failure::getMessage);
    }

    /** The same constraint on one pattern twice is no conflict: it applies. */
    @Test
    void theSameConstraintTwiceOnOnePatternApplies() throws Exception {
        var model = WebAppModel.builder(ROOT).securityRoles(List.of(ADMIN))
                .servlet(disabled(adminOnly(), PAGES))
                .initializer((types, ctx) -> ((ServletRegistration.Dynamic) ctx.getServletRegistration(JSP))
                        .setServletSecurity(adminOnly()))
                .build();

        var response = getAdminPage(model);

        assertNotEquals(200, response.statusCode(), response::body);
    }

    /** A descriptor constraint on the pattern wins over both servlets' (section 13.4.2): no conflict. */
    @Test
    void aDescriptorConstraintOnThePatternLeavesNoConflict() throws Exception {
        var model = WebAppModel.builder(ROOT).securityRoles(List.of(ADMIN))
                .securityConstraints(List.of(new SecurityConstraintDef(
                        List.of(new WebResourceCollectionDef("pages", List.of(PAGES), List.of(), List.of())),
                        List.of(ADMIN), null)))
                .servlet(disabled(adminOnly(), PAGES))
                .initializer((types, ctx) -> ((ServletRegistration.Dynamic) ctx.getServletRegistration(JSP))
                        .setServletSecurity(new ServletSecurityElement()))
                .build();

        var response = getAdminPage(model);

        assertNotEquals(200, response.statusCode(), response::body);
    }

    /** A {@code jsp-config} with one {@code jsp-property-group} on {@code pattern}. */
    private static jakarta.servlet.descriptor.JspConfigDescriptor propertyGroup(String pattern) throws Exception {
        String webXml = """
                <web-app>
                  <jsp-config>
                    <jsp-property-group><url-pattern>%s</url-pattern></jsp-property-group>
                  </jsp-config>
                </web-app>
                """.formatted(pattern);
        return io.vidocq.jakartaee.foy.internal.webxml.WebXmlParser.parse(new java.io.ByteArrayInputStream(
                webXml.getBytes(java.nio.charset.StandardCharsets.UTF_8))).jspConfigDescriptor();
    }

    /**
     * A constraint set on the engine's registration covers its patterns: taking one from it would serve those pages
     * without it, so the take is a conflict, as it was before BUG-20261210-151.
     */
    @Test
    void theEnginesPatternsUnderAConstraintStayItsOwn() throws Exception {
        var answers = new ConcurrentHashMap<String, String>();
        var model = WebAppModel.builder(ROOT).securityRoles(List.of(ADMIN))
                .initializer((types, ctx) -> {
                    var jsp = (ServletRegistration.Dynamic) ctx.getServletRegistration(JSP);
                    jsp.setServletSecurity(new ServletSecurityElement(
                            new HttpConstraintElement(ServletSecurity.TransportGuarantee.NONE, ADMIN)));
                    answers.put(GUARD, String.valueOf(ctx.addServlet(GUARD, new Named(GUARD))
                            .addMapping(PAGES)));
                }).build();

        var response = getAdminPage(model);

        assertEquals("[*.jsp]", answers.get(GUARD));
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
        var model = WebAppModel.builder(ROOT).securityRoles(List.of(ADMIN))
                .initializer((types, ctx) -> {
                    answers.put(GUARD, String.valueOf(ctx.addServlet(GUARD, new Named(GUARD))
                            .addMapping(PAGES)));
                    var jsp = (ServletRegistration.Dynamic) ctx.getServletRegistration(JSP);
                    jsp.setServletSecurity(new ServletSecurityElement(
                            new HttpConstraintElement(ServletSecurity.TransportGuarantee.NONE, ADMIN)));
                }).build();

        var response = getAdminPage(model);

        assertEquals("[]", answers.get(GUARD));
        assertNotEquals(200, response.statusCode(), response::body);
        assertFalse(response.body().contains(GUARD), response::body);
    }

    /** A disabled servlet is never served: it does not take the engine's patterns, which stay a conflict. */
    @Test
    void aDisabledServletDoesNotTakeTheEnginesPatterns() throws Exception {
        var answers = new ConcurrentHashMap<String, String>();
        var model = WebAppModel.builder(ROOT)
                .servlet(new WebAppModel.ServletDecl(OFF, Named.class, () -> new Named(OFF),
                        List.of("/off"), Map.of(), -1, true, null, null, false))
                .initializer((types, ctx) -> answers.put(OFF,
                        String.valueOf(ctx.getServletRegistration(OFF).addMapping(PAGES))))
                .build();

        var response = getAdminPage(model);

        assertEquals("[*.jsp]", answers.get(OFF));
        assertEquals(ENGINE, response.body(), "the page engine serves the page, never its source");
    }

    /**
     * BUG-20261210-157: a disabled servlet that the descriptor maps on {@code *.jsp} kept the engine off that
     * pattern, and the default servlet sent the page as its source; the engine keeps its pattern.
     */
    @Test
    void aDisabledServletMappedOnThePagesLeavesThemToTheEngine() throws Exception {
        var model = WebAppModel.builder(ROOT)
                .servlet(new WebAppModel.ServletDecl(OFF, Named.class, () -> new Named(OFF),
                        List.of(PAGES), Map.of(), -1, true, null, null, false))
                .build();

        var response = getAdminPage(model);

        assertFalse(response.body().contains("s3cr3t"), response::body);
        assertEquals(ENGINE, response.body());
    }

    /**
     * A disabled servlet leaves the engine the patterns the container registers for it, and only those: another
     * pattern it holds stays a conflict for the engine's registration too.
     */
    @Test
    void aDisabledServletLeavesTheEngineOnlyThePagePatterns() throws Exception {
        var answers = new ConcurrentHashMap<String, String>();
        var model = WebAppModel.builder(ROOT)
                .servlet(new WebAppModel.ServletDecl(OFF, Named.class, () -> new Named(OFF),
                        List.of("/off"), Map.of(), -1, true, null, null, false))
                .initializer((types, ctx) -> answers.put(JSP,
                        String.valueOf(ctx.getServletRegistration(JSP).addMapping("/off"))))
                .build();

        getAdminPage(model);

        assertEquals("[/off]", answers.get(JSP));
    }

    /** Once an application servlet took a pattern, the engine's registration cannot take it back. */
    @Test
    void theEngineCannotTakeBackAPatternTheApplicationTook() throws Exception {
        var answers = new ConcurrentHashMap<String, String>();
        var model = WebAppModel.builder(ROOT)
                .initializer((types, ctx) -> {
                    answers.put("a", String.valueOf(ctx.addServlet("a", new Named("a")).addMapping(PAGES)));
                    answers.put(JSP, String.valueOf(ctx.getServletRegistration(JSP).addMapping(PAGES)));
                }).build();

        var response = getAdminPage(model);

        assertEquals("[]", answers.get("a"));
        assertEquals("[*.jsp]", answers.get(JSP));
        assertEquals("a", response.body());
    }
}
