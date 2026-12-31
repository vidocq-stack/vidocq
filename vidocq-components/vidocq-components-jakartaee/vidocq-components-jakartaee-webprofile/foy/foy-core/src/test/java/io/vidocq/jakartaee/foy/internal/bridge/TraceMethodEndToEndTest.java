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
package io.vidocq.jakartaee.foy.internal.bridge;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.internal.TestServerLauncherAccess;
import io.vidocq.jakartaee.foy.internal.boot.DeployOptions;
import io.vidocq.jakartaee.foy.internal.boot.Deployment;
import io.vidocq.jakartaee.foy.internal.boot.WebAppDeployer;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code TRACE} request: refused by the container with 405 unless the context parameter
 * {@value ChappeServletBridge#ALLOW_TRACE_PARAMETER} is {@code true}, since the default {@code doTrace} of an
 * {@code HttpServlet} echoes the request headers, cookies and credentials included.
 */
class TraceMethodEndToEndTest {

    /** Counts the requests that reach it; {@code TRACE} and {@code OPTIONS} are those of {@code HttpServlet}. */
    public static class Plain extends HttpServlet {
        static final AtomicInteger SERVICED = new AtomicInteger();

        @Override protected void service(HttpServletRequest req, HttpServletResponse resp)
                throws jakarta.servlet.ServletException, IOException {
            SERVICED.incrementAndGet();
            super.service(req, resp);
        }

        @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write("GET");
        }
    }

    /** Sets its own {@code Allow} header, listing {@code TRACE}. */
    public static class OwnAllow extends HttpServlet {
        @Override protected void doOptions(HttpServletRequest req, HttpServletResponse resp) {
            resp.setHeader("Allow", "GET, TRACE, OPTIONS");
            resp.addHeader("Allow", "TRACE");
        }
    }

    private Server server;
    private Deployment deployment;
    private int port;

    @AfterEach
    void tearDown() {
        if (deployment != null) deployment.close();
        if (server != null) server.stop();
        Plain.SERVICED.set(0);
    }

    private void deploy(Consumer<WebAppModel.Builder> config) {
        var b = WebAppModel.builder("/ctx")
                .servlet(new ServletDecl("plain", Plain.class, Plain::new, List.of("/plain"), Map.of(), -1, true))
                .servlet(new ServletDecl("own", OwnAllow.class, OwnAllow::new, List.of("/own"), Map.of(), -1, true));
        config.accept(b);
        deployment = WebAppDeployer.deploy(b.build(), DeployOptions.defaults(getClass().getClassLoader()));
        var r = TestServerLauncherAccess.start(deployment.handler());
        server = r.server();
        port = r.port();
    }

    private HttpResponse<String> send(String method, String path) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Cookie", "JSESSIONID=secret-session")
                .header("Authorization", "Basic c2VjcmV0OnNlY3JldA==")
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void traceIsRefusedByDefaultBeforeAnyServlet() throws Exception {
        deploy(_ -> { });
        for (String path : List.of("/ctx/plain", "/ctx/missing", "/ctx/")) {
            var r = send("TRACE", path);
            assertEquals(405, r.statusCode(), path);
            assertEquals("GET, HEAD, POST, PUT, DELETE, OPTIONS", r.headers().firstValue("Allow").orElseThrow(), path);
            assertFalse(r.body().contains("secret"), r.body());
            assertFalse(r.body().contains("c2VjcmV0"), r.body());
        }
        assertEquals(0, Plain.SERVICED.get(), "no servlet saw the TRACE request");
    }

    @Test
    void theOptionsOfAnHttpServletDoNotListARefusedTrace() throws Exception {
        deploy(_ -> { });
        var plain = send("OPTIONS", "/ctx/plain");
        assertEquals(200, plain.statusCode());
        String allow = plain.headers().firstValue("Allow").orElseThrow();
        assertFalse(allow.contains("TRACE"), allow);
        assertTrue(allow.contains("GET") && allow.contains("OPTIONS"), allow);

        var own = send("OPTIONS", "/ctx/own");
        assertEquals(List.of("GET, OPTIONS"), own.headers().allValues("Allow"));
    }

    @Test
    void theContextParameterLetsTraceReachTheServlet() throws Exception {
        deploy(b -> b.contextParam(ChappeServletBridge.ALLOW_TRACE_PARAMETER, "TRUE"));
        var r = send("TRACE", "/ctx/plain");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().startsWith("TRACE /ctx/plain"), r.body());
        assertEquals(1, Plain.SERVICED.get());
        String allow = send("OPTIONS", "/ctx/plain").headers().firstValue("Allow").orElseThrow();
        assertTrue(allow.contains("TRACE"), allow);
    }

    @Test
    void falseKeepsTraceRefused() throws Exception {
        deploy(b -> b.contextParam(ChappeServletBridge.ALLOW_TRACE_PARAMETER, "false"));
        assertEquals(405, send("TRACE", "/ctx/plain").statusCode());
    }

    @Test
    void anotherValueStopsTheDeployment() {
        var model = WebAppModel.builder("/ctx")
                .servlet(new ServletDecl("plain", Plain.class, Plain::new, List.of("/plain"), Map.of(), -1, true))
                .contextParam(ChappeServletBridge.ALLOW_TRACE_PARAMETER, "yes").build();
        var options = DeployOptions.defaults(getClass().getClassLoader());
        var e = assertThrows(IllegalArgumentException.class, () -> WebAppDeployer.deploy(model, options));
        assertTrue(e.getMessage().contains(ChappeServletBridge.ALLOW_TRACE_PARAMETER), e.getMessage());
    }
}
