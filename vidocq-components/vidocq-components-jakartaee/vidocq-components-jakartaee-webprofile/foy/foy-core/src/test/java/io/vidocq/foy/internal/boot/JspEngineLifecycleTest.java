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

import io.vidocq.foy.spi.jsp.JspEngine;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServlet;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JspEngineLifecycleTest {
    @Test
    void deploymentWithoutAnEngineStillAcceptsJspFileDeclarations() {
        var model = WebAppModel.builder("/pages").servlet(new WebAppModel.ServletDecl("named", null, null,
                List.of("/named"), java.util.Map.of(), 1, false, null, null, true, "/hello.jsp")).build();
        try (var deployed = WebAppDeployer.deploy(model, DeployOptions.defaults(getClass().getClassLoader()), ModuleLayer.boot(), null)) {
            // BUG-20261210-112: a stand-in that answers 500 keeps the page's URLs and constraint.
            assertEquals(1, deployed.initializedServlets().size());
            assertInstanceOf(InitFailureServlet.class, deployed.initializedServlets().getFirst());
            assertNull(deployed.servletContext().getServletRegistration("named").getClassName());
            assertNull(deployed.servletContext().getServletRegistration("jsp"));
        }
    }

    @Test
    void engineIsReadyBeforeInitializersAndClosesAfterServlets() {
        var events = new ArrayList<String>();
        JspEngine engine = (context, layer) -> {
            events.add("open");
            return new JspEngine.Application() {
                @Override public Servlet servlet() { return new CountingServlet("default", events); }
                @Override public Servlet servletFor(String path) { events.add("factory:" + path); return new CountingServlet("alias", events); }
                @Override public void close() { events.add("close"); }
            };
        };
        var model = WebAppModel.builder("/pages").initializer((types, context) -> {
            assertEquals(List.of("open"), events);
            var registration = context.addJspFile("alias", "/hello.jsp");
            assertNotNull(registration); registration.addMapping("/alias");
        }).build();
        var deployed = WebAppDeployer.deploy(model, DeployOptions.defaults(getClass().getClassLoader()), ModuleLayer.boot(), engine);
        assertEquals(java.util.Set.of("*.jsp", "*.jspx"), java.util.Set.copyOf(deployed.servletContext().getServletRegistration("jsp").getMappings()));
        assertEquals(2, deployed.initializedServlets().size());
        var deployedContext = deployed.servletContext();
        assertThrows(IllegalStateException.class, () -> deployedContext.addJspFile("late", "/hello.jsp"));
        deployed.close(); deployed.close();
        assertEquals("close", events.getLast());
        assertEquals(1, events.stream().filter("close"::equals).count());
        assertTrue(events.contains("destroy:alias")); assertTrue(events.contains("destroy:default"));
    }

    @Test
    void failureDuringInitializationStillClosesTheEngine() {
        int[] closed = {0};
        JspEngine engine = (context, layer) -> new JspEngine.Application() {
            @Override public Servlet servlet() { return new HttpServlet() { }; }
            @Override public Servlet servletFor(String path) { return new HttpServlet() { }; }
            @Override public void close() { closed[0]++; }
        };
        var model = WebAppModel.builder("/pages").initializer((types, context) -> { throw new IllegalStateException("broken initializer"); }).build();
        var options = DeployOptions.defaults(getClass().getClassLoader());
        var bootLayer = ModuleLayer.boot();
        assertThrows(IllegalStateException.class, () -> WebAppDeployer.deploy(model, options, bootLayer, engine));
        assertEquals(1, closed[0]);
    }

    @Test
    void descriptorJspFilesUseEngineFactoriesWithoutLoadingServletClasses() {
        var events = new ArrayList<String>();
        var model = WebAppModel.builder("/pages").servlet(new WebAppModel.ServletDecl("named", null, null,
                List.of("/named"), java.util.Map.of("key", "value"), 1, false, null, null, true, "/hello.jsp")).build();
        JspEngine engine = (context, layer) -> new JspEngine.Application() {
            @Override public Servlet servlet() { return new CountingServlet("default", events); }
            @Override public Servlet servletFor(String path) { events.add("factory:" + path); return new CountingServlet("named", events); }
            @Override public void close() { events.add("close"); }
        };
        try (var deployed = WebAppDeployer.deploy(model, DeployOptions.defaults(getClass().getClassLoader()), ModuleLayer.boot(), engine)) {
            assertTrue(events.contains("factory:/hello.jsp"));
            assertEquals("value", deployed.servletContext().getServletRegistration("named").getInitParameter("key"));
        }
    }

    /** What a {@code javax.servlet} listener of a TLD is to Foy: an {@code EventListener} of no Servlet interface. */
    public static final class LegacyTldListener implements java.util.EventListener {
    }

    /** BUG-20261210-111: a TLD listener of no Servlet listener interface fails the deployment, as a web.xml one. */
    @Test
    void aTldListenerOfNoServletListenerInterfaceFailsTheDeployment() {
        int[] closed = {0};
        JspEngine engine = (context, layer) -> new JspEngine.Application() {
            @Override public Servlet servlet() { return new HttpServlet() { }; }
            @Override public Servlet servletFor(String path) { return new HttpServlet() { }; }
            @Override public List<JspEngine.Listener> listeners() {
                return List.of(new JspEngine.Listener(LegacyTldListener.class, LegacyTldListener::new));
            }
            @Override public void close() { closed[0]++; }
        };
        var model = WebAppModel.builder("/pages").build();
        var options = DeployOptions.defaults(getClass().getClassLoader());
        var bootLayer = ModuleLayer.boot();

        var ex = assertThrows(IllegalStateException.class, () -> WebAppDeployer.deploy(model, options, bootLayer, engine));

        assertTrue(ex.getMessage().contains(LegacyTldListener.class.getName())
                && ex.getMessage().contains("no Servlet listener interface"), ex::getMessage);
        assertEquals(1, closed[0]);
    }

    /**
     * BUG-20261210-115: the stand-in that keeps pages from being sent as their source without an engine is no
     * registration: an application that brings its own JSP servlet still names it {@code jsp} and maps it on
     * {@code *.jsp}.
     */
    @Test
    void withoutAnEngineTheJspNameAndPatternsStayFree() {
        var conflicts = new ArrayList<String>();
        var model = WebAppModel.builder("/pages").initializer((types, context) ->
                conflicts.addAll(context.addServlet("jsp", new HttpServlet() { }).addMapping("*.jsp"))).build();
        try (var deployed = WebAppDeployer.deploy(model, DeployOptions.defaults(getClass().getClassLoader()),
                ModuleLayer.boot(), null)) {
            assertEquals(List.of(), conflicts);
            assertEquals(List.of("*.jsp"),
                    List.copyOf(deployed.servletContext().getServletRegistration("jsp").getMappings()));
        }
    }

    public static final class CountingServlet extends HttpServlet {
        private final String name; private final List<String> events;
        public CountingServlet(String name, List<String> events) { this.name = name; this.events = events; }
        @Override public void init() { events.add("init:" + name); }
        @Override public void destroy() { events.add("destroy:" + name); }
    }
}
