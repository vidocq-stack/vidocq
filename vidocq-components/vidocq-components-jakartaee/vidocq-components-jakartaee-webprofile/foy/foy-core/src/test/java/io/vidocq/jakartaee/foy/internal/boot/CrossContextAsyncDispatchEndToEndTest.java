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
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A request dispatcher obtained from the request of a cross-context async dispatch
 * ({@code AsyncContext.dispatch(ServletContext, String)}) resolves its path in the context the request was
 * dispatched to, absolute or relative (Servlet 6.1 section 9.1: the request's paths, and so its dispatchers, are
 * those of that context). Only the caller application is served: the target is reached by dispatch.
 */
@Timeout(30)
class CrossContextAsyncDispatchEndToEndTest {

    private static final String CALLER = "/caller";
    private static final String TARGET = "/target";

    /** {@code /start?to=<path>}: dispatches asynchronously to {@code /page} of the target, which forwards to {@code to}. */
    public static final class StartServlet extends HttpServlet {
        @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp) {
            req.startAsync().dispatch(getServletContext().getContext(TARGET), "/page/x?to=" + req.getParameter("to"));
        }
    }

    /** The target's {@code /page/*}: forwards to the path of {@code to}. */
    public static final class PageServlet extends HttpServlet {
        @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp)
                throws ServletException, IOException {
            req.getRequestDispatcher(req.getParameter("to")).forward(req, resp);
        }
    }

    /** Writes which application it belongs to and the paths it sees. */
    public static final class LeafServlet extends HttpServlet {
        private final String owner;

        LeafServlet(String owner) { this.owner = owner; }

        @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write(owner + " " + req.getServletPath() + "|" + req.getPathInfo());
        }
    }

    private final HttpClient client = HttpClient.newHttpClient();
    private Deployment target;
    private Deployment caller;
    private Server server;
    private int port;

    @BeforeEach
    void deployBoth() {
        target = WebAppDeployer.deploy(WebAppModel.builder(TARGET)
                        .servlet(new ServletDecl("page", PageServlet.class, PageServlet::new, List.of("/page/*"),
                                Map.of(), -1, true))
                        .servlet(new ServletDecl("leaf", LeafServlet.class, () -> new LeafServlet("TARGET"),
                                List.of("/leaf/*", "/page/leaf"), Map.of(), -1, true))
                        .build(),
                DeployOptions.defaults(getClass().getClassLoader()));
        caller = WebAppDeployer.deploy(WebAppModel.builder(CALLER)
                        .servlet(new ServletDecl("start", StartServlet.class, StartServlet::new, List.of("/start"),
                                Map.of(), -1, true))
                        .servlet(new ServletDecl("leaf", LeafServlet.class, () -> new LeafServlet("CALLER"),
                                List.of("/leaf/*", "/page/leaf"), Map.of(), -1, true))
                        .build(),
                DeployOptions.defaults(getClass().getClassLoader()));
        var started = io.vidocq.jakartaee.foy.internal.TestServerLauncherAccess.start(caller.handler());
        server = started.server();
        port = started.port();
    }

    @AfterEach
    void tearDown() {
        if (target != null) target.close();
        if (caller != null) caller.close();
        if (server != null) server.stop();
        client.close();
    }

    @Test
    void anAbsolutePathResolvesInTheContextDispatchedTo() throws Exception {
        var response = get("/start?to=/leaf/abs");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("TARGET /leaf|/abs", response.body());
    }

    @Test
    void aRelativePathResolvesAgainstTheDispatchedPathInTheContextDispatchedTo() throws Exception {
        var response = get("/start?to=leaf");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("TARGET /page/leaf|null", response.body());
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + CALLER + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
