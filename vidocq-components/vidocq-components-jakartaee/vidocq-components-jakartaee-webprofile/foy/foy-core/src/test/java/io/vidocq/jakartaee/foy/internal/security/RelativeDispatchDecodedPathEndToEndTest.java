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

import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import io.vidocq.jakartaee.foy.internal.error.ErrorPageRegistry;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.LoginConfigDef;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static io.vidocq.jakartaee.foy.internal.security.SecureApp.constraint;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A relative dispatcher path (Servlet 6.1 section 9.1) is resolved against the current request path, which is decoded
 * (section 3.5.2): a {@code ?} the client sent as {@code %3F} is a character of a segment, never the start of the
 * dispatch query. Otherwise the client chooses where the dispatch path ends, and a forward or an include lands on a
 * resource a security constraint protects (constraints apply to the client's request only, section 13.8)
 * (BUG-20261204-12).
 */
class RelativeDispatchDecodedPathEndToEndTest {

    /**
     * The application's front servlet on {@code /pages/*}: a REQUEST, an ASYNC dispatch or a FORWARD dispatches to the
     * relative {@code view?k=1} ({@code y} first when the path ends with {@code /deep}), and the dispatch to
     * {@code .../view} writes the paths it sees. {@code mode=include} includes instead of forwarding,
     * {@code mode=async} first dispatches the request again asynchronously to the same path.
     */
    public static class Front extends HttpServlet {
        @Override protected void service(HttpServletRequest req, HttpServletResponse resp)
                throws ServletException, IOException {
            String mode = req.getParameter("mode");
            boolean include = req.getDispatcherType() == DispatcherType.INCLUDE;
            String servletPath = include ? (String) req.getAttribute(RequestDispatcher.INCLUDE_SERVLET_PATH)
                    : req.getServletPath();
            String pathInfo = include ? (String) req.getAttribute(RequestDispatcher.INCLUDE_PATH_INFO)
                    : req.getPathInfo();
            if (pathInfo != null && pathInfo.endsWith("/view")) {
                resp.getWriter().write("FRONT " + req.getDispatcherType() + " " + servletPath + "|" + pathInfo
                        + "|k=" + req.getParameter("k"));
                return;
            }
            if ("async".equals(mode) && req.getDispatcherType() == DispatcherType.REQUEST) {
                req.startAsync().dispatch();
                return;
            }
            String next = pathInfo != null && pathInfo.endsWith("/deep") ? "y" : "view?k=1";
            RequestDispatcher rd = req.getRequestDispatcher(next);
            if ("include".equals(mode)) rd.include(req, resp);
            else rd.forward(req, resp);
        }
    }

    /** Starts an async cycle and dispatches it to {@code /pages/sub/x}. */
    public static class Start extends HttpServlet {
        @Override protected void service(HttpServletRequest req, HttpServletResponse resp) {
            req.startAsync().dispatch("/pages/sub/x");
        }
    }

    /** The error page {@code /errors/page}: forwards to the relative {@code view}, which writes the paths it sees. */
    public static class Errors extends HttpServlet {
        @Override protected void service(HttpServletRequest req, HttpServletResponse resp)
                throws ServletException, IOException {
            if (req.getDispatcherType() == DispatcherType.ERROR) {
                req.getRequestDispatcher("view").forward(req, resp);
                return;
            }
            resp.getWriter().write("ERRORS " + req.getDispatcherType() + " " + req.getServletPath() + "|"
                    + req.getPathInfo());
        }
    }

    /** The protected resource: {@code /pages/admin}, for role {@code admin} only. */
    public static class Admin extends HttpServlet {
        @Override protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write("ADMIN");
        }
    }

    private static WebAppModel model() {
        return WebAppModel.builder("/")
                .servlet(new ServletDecl("front", Front.class, Front::new, List.of("/pages/*"), Map.of(), -1, true))
                .servlet(new ServletDecl("start", Start.class, Start::new, List.of("/start"), Map.of(), -1, true))
                .servlet(new ServletDecl("admin", Admin.class, Admin::new, List.of("/pages/admin"), Map.of(), -1,
                        true))
                .servlet(new ServletDecl("errors", Errors.class, Errors::new, List.of("/errors/*"), Map.of(), -1,
                        true))
                .errorPages(new ErrorPageRegistry().register(404, "/errors/page"))
                .securityConstraints(List.of(constraint(List.of("/pages/admin"), List.of(), List.of(),
                        List.of("admin"), null)))
                .loginConfig(new LoginConfigDef("BASIC", "Corp", null, null))
                .build();
    }

    @Test
    void theProtectedResourceChallengesAnonymous() throws Exception {
        try (var app = new SecureApp(model())) {
            assertEquals(401, app.get("/pages/admin").statusCode());
        }
    }

    @Test
    void aRelativeForwardResolvesAgainstTheRequestPath() throws Exception {
        try (var app = new SecureApp(model())) {
            var response = app.get("/pages/sub/x");

            assertEquals(200, response.statusCode(), response.body());
            assertEquals("FRONT FORWARD /pages|/sub/view|k=1", response.body());
        }
    }

    @Test
    void anEncodedQuestionMarkInTheRequestPathDoesNotCutARelativeForward() throws Exception {
        try (var app = new SecureApp(model())) {
            var response = app.get("/pages/admin%3F/x");

            assertEquals(200, response.statusCode(), response.body());
            assertEquals("FRONT FORWARD /pages|/admin?/view|k=1", response.body());
        }
    }

    @Test
    void anEncodedQuestionMarkInTheRequestPathDoesNotCutARelativeInclude() throws Exception {
        try (var app = new SecureApp(model())) {
            var response = app.get("/pages/admin%3F/x?mode=include");

            assertEquals(200, response.statusCode(), response.body());
            assertEquals("FRONT INCLUDE /pages|/admin?/view|k=1", response.body());
        }
    }

    @Test
    void aForwardTargetHoldingAQuestionMarkResolvesItsOwnRelativeForward() throws Exception {
        try (var app = new SecureApp(model())) {
            var response = app.get("/pages/admin%3F/deep");

            assertEquals(200, response.statusCode(), response.body());
            assertEquals("FRONT FORWARD /pages|/admin?/view|k=1", response.body());
        }
    }

    @Test
    void anIncludeTargetHoldingAQuestionMarkResolvesItsOwnRelativeInclude() throws Exception {
        try (var app = new SecureApp(model())) {
            var response = app.get("/pages/admin%3F/deep?mode=include");

            assertEquals(200, response.statusCode(), response.body());
            assertEquals("FRONT INCLUDE /pages|/admin?/view|k=1", response.body());
        }
    }

    @Test
    void anAsyncDispatchOfAPathHoldingAQuestionMarkDoesNotCutARelativeForward() throws Exception {
        try (var app = new SecureApp(model())) {
            var response = app.get("/pages/admin%3F/x?mode=async");

            assertEquals(200, response.statusCode(), response.body());
            assertEquals("FRONT FORWARD /pages|/admin?/view|k=1", response.body());
        }
    }

    @Test
    void aRelativeForwardAfterAnAsyncDispatchResolvesAgainstTheDispatchedPath() throws Exception {
        try (var app = new SecureApp(model())) {
            var response = app.get("/start");

            assertEquals(200, response.statusCode(), response.body());
            assertEquals("FRONT FORWARD /pages|/sub/view|k=1", response.body());
        }
    }

    @Test
    void aRelativeForwardFromAnErrorPageResolvesAgainstTheErrorPageLocation() throws Exception {
        try (var app = new SecureApp(model())) {
            var response = app.get("/missing%3F/x");

            assertEquals(404, response.statusCode(), response.body());
            assertEquals("ERRORS FORWARD /errors|/view", response.body());
        }
    }

    @Test
    void otherDecodedDelimitersInTheRequestPathStayCharactersOfTheirSegment() throws Exception {
        try (var app = new SecureApp(model())) {
            assertEquals("FRONT FORWARD /pages|/admin#/view|k=1", app.get("/pages/admin%23/x").body());
            assertEquals("FRONT FORWARD /pages|/admin;/view|k=1", app.get("/pages/admin%3B/x").body());
            assertEquals(400, app.get("/pages/admin%2F/x").statusCode(), "an encoded separator is refused");
            assertEquals(401, app.get("/pages/x/%2E%2E/admin").statusCode(),
                    "dot segments are resolved before the constraints are matched");
        }
    }
}
