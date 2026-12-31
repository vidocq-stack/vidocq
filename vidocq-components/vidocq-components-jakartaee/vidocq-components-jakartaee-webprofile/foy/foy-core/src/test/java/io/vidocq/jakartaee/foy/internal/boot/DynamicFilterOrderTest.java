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
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.*;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletContainerInitializer;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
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
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** BUG-20261114-01: dynamic filter mappings honour {@code isMatchAfter}. */
class DynamicFilterOrderTest {

    static final List<String> TRACE = new CopyOnWriteArrayList<>();

    private Server server;
    private Deployment deployment;

    @AfterEach
    void tearDown() {
        if (deployment != null) deployment.close();
        if (server != null) server.stop();
        TRACE.clear();
    }

    public static class Tracing implements Filter {
        private final String id;
        public Tracing() { this("?"); }
        Tracing(String id) { this.id = id; }
        @Override public void doFilter(ServletRequest q, ServletResponse r, FilterChain c)
                throws IOException, ServletException {
            TRACE.add(id);
            c.doFilter(q, r);
        }
    }

    public static class Target extends HttpServlet {
        @Override protected void doGet(HttpServletRequest q, HttpServletResponse r) throws IOException {
            r.getWriter().write(String.join(",", TRACE));
        }
    }

    private String get(WebAppModel.Builder model) throws Exception {
        deployment = WebAppDeployer.deploy(model.build(), DeployOptions.defaults(getClass().getClassLoader()));
        var started = io.vidocq.jakartaee.foy.internal.TestServerLauncherAccess.start(deployment.handler());
        server = started.server();
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + started.port() + "/t")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    private static WebAppModel.Builder base(ServletContainerInitializer sci) {
        return WebAppModel.builder("/")
                .servlet(new ServletDecl("t", Target.class, Target::new, List.of("/t"), Map.of(),
                        Integer.MIN_VALUE, true))
                .filter(new FilterDecl("m", Tracing.class, () -> new Tracing("M"), Map.of(), false))
                .initializer(sci);
    }

    @Test
    void dynamicFilterMappingsHonourIsMatchAfter() throws Exception {
        ServletContainerInitializer sci = (classes, ctx) -> {
            ctx.addFilter("a", new Tracing("A")).addMappingForUrlPatterns(null, true, "/*");
            ctx.addFilter("b", new Tracing("B")).addMappingForUrlPatterns(null, false, "/*");
        };
        var model = base(sci)
                .filterMapping(new FilterMappingDecl("m", "/*", null, Set.of(DispatcherType.REQUEST)));
        assertEquals("B,M,A", get(model));
    }

    @Test
    void dynamicServletNameMappingsHonourIsMatchAfter() throws Exception {
        ServletContainerInitializer sci = (classes, ctx) -> {
            ctx.addFilter("a", new Tracing("A")).addMappingForServletNames(null, true, "t");
            ctx.addFilter("b", new Tracing("B")).addMappingForServletNames(null, false, "t");
        };
        var model = base(sci)
                .filterMapping(new FilterMappingDecl("m", null, "t", Set.of(DispatcherType.REQUEST)));
        assertEquals("B,M,A", get(model));
    }

    /** BUG-20261210-16: a mapping added in code to a declared filter is routed, not only reported. */
    @Test
    void aUrlMappingAddedInCodeToADeclaredFilterIsRouted() throws Exception {
        ServletContainerInitializer sci = (classes, ctx) ->
                ctx.getFilterRegistration("m").addMappingForUrlPatterns(null, true, "/t");
        assertEquals("M", get(base(sci)));
    }

    @Test
    void mappingsAddedInCodeToADeclaredFilterHonourIsMatchAfter() throws Exception {
        ServletContainerInitializer sci = (classes, ctx) -> {
            ctx.addFilter("a", new Tracing("A")).addMappingForUrlPatterns(null, true, "/*");
            ctx.getFilterRegistration("m").addMappingForUrlPatterns(null, false, "/t");
        };
        var model = base(sci)
                .filter(new FilterDecl("d", Tracing.class, () -> new Tracing("D"), Map.of(), false))
                .filterMapping(new FilterMappingDecl("d", "/*", null, Set.of(DispatcherType.REQUEST)));
        assertEquals("M,D,A", get(model));
    }

    @Test
    void aDeclaredMappingIsRoutedOnceWhenCodeAddsAnother() throws Exception {
        ServletContainerInitializer sci = (classes, ctx) ->
                ctx.getFilterRegistration("m").addMappingForUrlPatterns(null, true, "/elsewhere");
        var model = base(sci)
                .filterMapping(new FilterMappingDecl("m", "/*", null, Set.of(DispatcherType.REQUEST)));
        assertEquals("M", get(model));
    }

    /** What {@link LateMapper#init()} saw of each change it tried, by change. */
    static final Map<String, String> LATE = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * A load-on-startup servlet that, in its {@code init()}, tries to change the configuration the deployer already
     * read: each change is recorded as {@code ISE} when refused, {@code accepted} otherwise.
     */
    public static class LateMapper extends HttpServlet {
        @Override public void init() {
            var ctx = getServletContext();
            attempt("filter url", () -> ctx.getFilterRegistration("m").addMappingForUrlPatterns(null, true, "/t"));
            attempt("filter name", () -> ctx.getFilterRegistration("m").addMappingForServletNames(null, true, "t"));
            attempt("servlet", () -> ctx.getServletRegistration("t").addMapping("/late"));
            attempt("add filter", () -> ctx.addFilter("late", new Tracing("L")));
            attempt("add servlet", () -> ctx.addServlet("late", new Target()));
            LATE.put("reported", String.valueOf(ctx.getFilterRegistration("m").getUrlPatternMappings()));
        }

        private static void attempt(String change, Runnable action) {
            try {
                action.run();
                LATE.put(change, "accepted");
            } catch (IllegalStateException _) {
                LATE.put(change, "ISE");
            }
        }
    }

    /**
     * BUG-20261210-16: once the deployer read the registrations, a change to them would be reported and never routed:
     * it is refused with {@code IllegalStateException}, as after the initialization of the context.
     */
    @Test
    void aChangeAfterTheDeployerReadTheRegistrationsIsRefused() throws Exception {
        LATE.clear();
        var model = base((classes, ctx) -> { })
                .servlet(new ServletDecl("mapper", LateMapper.class, LateMapper::new, List.of("/mapper"), Map.of(),
                        1, true));

        assertEquals("", get(model));

        assertEquals(Map.of("filter url", "ISE", "filter name", "ISE", "servlet", "ISE", "add filter", "ISE",
                "add servlet", "ISE", "reported", "[]"), Map.copyOf(LATE));
    }
}
