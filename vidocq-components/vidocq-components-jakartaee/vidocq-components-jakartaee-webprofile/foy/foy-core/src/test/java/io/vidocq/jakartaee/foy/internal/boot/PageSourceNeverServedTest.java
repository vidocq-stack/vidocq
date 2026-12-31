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

import io.vidocq.jakartaee.foy.internal.LogCapture;
import io.vidocq.jakartaee.foy.internal.TestServerLauncherAccess;
import io.vidocq.jakartaee.foy.internal.container.DefaultServlet;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.spi.jsp.JspEngine;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261219-45: the default servlet never sends a page source ({@code *.jsp}, {@code *.jspx}, {@code *.jspf}, a
 * {@code jsp-property-group} pattern) to a client, whatever servlet holds, or fails to hold, the page patterns. An
 * application servlet named {@code jsp} kept the engine off them, and a fragment outside {@code WEB-INF} matched no
 * servlet at all: both were sent as their source. A servlet named {@code jsp} beside an engine is now reported.
 */
class PageSourceNeverServedTest {

    private static final String SECRET = "s3cr3t";
    private static final String SOURCE = "<% String password = \"" + SECRET + "\"; %>";
    private static final String ENGINE = "engine";
    private static final String JSP = "jsp";
    private static final String ADMIN_PAGE = "/admin.jsp";
    private static final String FRAGMENT = "/includes/header.jspf";
    private static final String MENU = "<nav>menu</nav>";

    @TempDir
    Path root;

    /** Whether the resources have a {@code file:} URL; without one, nothing checks the case of their names. */
    private boolean fileUrls = true;

    /** Serves the files under {@code root} as the application's resources, with or without a {@code file:} URL. */
    private record Provider(Path root, boolean fileUrls) implements VidocqServletContext.ResourceProvider {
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
                return fileUrls && Files.exists(p) ? p.toUri().toURL() : null;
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

    /** Forwards to, or includes, the path its {@code to} parameter names. */
    public static final class Dispatching extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest q, HttpServletResponse r) throws ServletException, IOException {
            var dispatcher = q.getRequestDispatcher(q.getParameter("to"));
            if (q.getParameter("include") != null) dispatcher.include(q, r);
            else dispatcher.forward(q, r);
        }
    }

    /** Hands the request to the container default servlet by name, keeping the client's path. */
    public static final class NamedDispatching extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest q, HttpServletResponse r) throws ServletException, IOException {
            var dispatcher = getServletContext().getNamedDispatcher(DefaultServlet.NAME);
            if (q.getParameter("include") != null) dispatcher.include(q, r);
            else dispatcher.forward(q, r);
        }
    }

    /** Dispatches the request asynchronously: back to the client's path, or to the path its {@code to} names. */
    public static final class AsyncDispatching implements Filter {
        @Override
        public void doFilter(ServletRequest q, ServletResponse r, FilterChain chain) {
            String to = q.getParameter("to");
            var async = q.startAsync();
            if (to == null) async.dispatch();
            else async.dispatch(to);
        }
    }

    @BeforeEach
    void pages() throws IOException {
        Files.createDirectories(root.resolve("includes"));
        Files.createDirectories(root.resolve("pages"));
        Files.writeString(root.resolve("admin.jsp"), SOURCE);
        Files.writeString(root.resolve("doc.jspx"), SOURCE);
        Files.writeString(root.resolve("includes/header.jspf"), SOURCE);
        Files.writeString(root.resolve("pages/report.html"), SOURCE);
        Files.writeString(root.resolve("layout.tpl"), SOURCE);
        Files.writeString(root.resolve("page.html"), "HTML");
    }

    private static JspEngine engine() {
        return (context, layer) -> new JspEngine.Application() {
            @Override public Servlet servlet() { return new Named(ENGINE); }
            @Override public Servlet servletFor(String path) { return new Named("engine:" + path); }
            @Override public void close() { /* nothing held */ }
        };
    }

    /** A servlet of the application named {@code jsp}, mapped elsewhere than on the pages. */
    private static WebAppModel.ServletDecl servletNamedJsp() {
        return new WebAppModel.ServletDecl(JSP, Named.class, () -> new Named("home"), List.of("/home"), Map.of(),
                -1, true);
    }

    private static WebAppModel.ServletDecl dispatching() {
        return new WebAppModel.ServletDecl("dispatching", Dispatching.class, Dispatching::new, List.of("/dispatch"),
                Map.of(), -1, true);
    }

    /** Deploys {@code model} ({@code engine} may be null) and answers the GET of each path, in order. */
    private Map<String, HttpResponse<String>> get(WebAppModel model, JspEngine engine, String... paths)
            throws Exception {
        var options = DeployOptions.defaults(getClass().getClassLoader())
                .withResourceProvider(new Provider(root, fileUrls));
        var responses = new LinkedHashMap<String, HttpResponse<String>>();
        try (var deployed = engine == null ? WebAppDeployer.deploy(model, options)
                : WebAppDeployer.deploy(model, options, ModuleLayer.boot(), engine)) {
            var started = TestServerLauncherAccess.start(deployed.handler());
            try (var _ = started.server(); var client = HttpClient.newHttpClient()) {
                for (String path : paths) {
                    responses.put(path, client.send(HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + started.port() + path)).GET().build(),
                            HttpResponse.BodyHandlers.ofString()));
                }
            }
        }
        return responses;
    }

    private static void assertNotFound(Map<String, HttpResponse<String>> responses, String... paths) {
        for (String path : paths) {
            var response = responses.get(path);
            assertFalse(response.body().contains(SECRET), () -> path + " sent its source: " + response.body());
            assertEquals(404, response.statusCode(), path);
        }
    }

    @Test
    void aServletNamedJspDoesNotLetTheDefaultServletSendThePages() throws Exception {
        var model = WebAppModel.builder("/").servlet(servletNamedJsp())
                .jspConfigDescriptor(propertyGroup("/pages/*", "*.tpl")).build();

        var responses = get(model, engine(), ADMIN_PAGE, "/doc.jspx", "/pages/report.html", "/layout.tpl",
                "/page.html", "/home");

        assertNotFound(responses, ADMIN_PAGE, "/doc.jspx", "/pages/report.html", "/layout.tpl");
        assertEquals("HTML", responses.get("/page.html").body(), "the other files are still served");
        assertEquals("home", responses.get("/home").body());
    }

    @Test
    void aFragmentIsNeverSentAsItsSourceWithAnEngine() throws Exception {
        var responses = get(WebAppModel.builder("/").build(), engine(), FRAGMENT, ADMIN_PAGE);

        assertNotFound(responses, FRAGMENT);
        assertEquals(ENGINE, responses.get(ADMIN_PAGE).body(), "the engine still serves the pages");
    }

    /** Without an engine nor a {@code jsp-config}: the built-in extensions alone keep the fragment out. */
    @Test
    void aFragmentIsNeverSentAsItsSourceWithoutEngineNorJspConfig() throws Exception {
        var responses = get(WebAppModel.builder("/").build(), null, FRAGMENT);

        assertNotFound(responses, FRAGMENT);
    }

    @Test
    void aPropertyGroupMappedOnTheEngineStillGoesToIt() throws Exception {
        var model = WebAppModel.builder("/").jspConfigDescriptor(propertyGroup("*.jspf")).build();

        var responses = get(model, engine(), FRAGMENT);

        assertEquals(ENGINE, responses.get(FRAGMENT).body());
    }

    /**
     * As for {@code WEB-INF/}, only a client request is refused: a forward or an include is the application's choice,
     * and a dynamic include of an HTML fragment keeps working.
     */
    @Test
    void anIncludeOrAForwardTheApplicationChoosesStillReachesTheFragment() throws Exception {
        Files.writeString(root.resolve("includes/menu.jspf"), MENU);
        var model = WebAppModel.builder("/").servlet(dispatching()).build();
        String include = "/dispatch?include=1&to=/includes/menu.jspf";
        String forward = "/dispatch?to=/includes/menu.jspf";

        var responses = get(model, engine(), include, forward, "/includes/menu.jspf");

        assertEquals(MENU, responses.get(include).body());
        assertEquals(MENU, responses.get(forward).body());
        assertEquals(404, responses.get("/includes/menu.jspf").statusCode(), "a client request is still refused");
    }

    /**
     * A named forward or include keeps the client's path: a servlet on {@code /assets/*} that hands every request to
     * the default servlet by name does not let a client read a page source under it.
     */
    @Test
    void aNamedDispatchKeepsTheClientsPathAndIsRefused() throws Exception {
        Files.createDirectories(root.resolve("assets"));
        Files.writeString(root.resolve("assets/header.jspf"), SOURCE);
        Files.writeString(root.resolve("assets/style.css"), "CSS");
        var model = WebAppModel.builder("/").servlet(new WebAppModel.ServletDecl("assets", NamedDispatching.class,
                NamedDispatching::new, List.of("/assets/*"), Map.of(), -1, true)).build();
        String forward = "/assets/header.jspf";
        String include = "/assets/header.jspf?include=1";

        var responses = get(model, engine(), forward, include, "/assets/style.css");

        assertNotFound(responses, forward);
        var included = responses.get(include);
        assertFalse(included.body().contains(SECRET), included::body);
        assertEquals(500, included.statusCode(), "a named include of a page source fails as a missing resource");
        assertEquals("CSS", responses.get("/assets/style.css").body(), "a named dispatch still serves the rest");
    }

    /**
     * {@code AsyncContext.dispatch()} goes back to the client's path: a page source there is refused. An async
     * dispatch to a path the application names still reaches the fragment.
     */
    @Test
    void anAsyncDispatchBackToTheClientsPathIsRefused() throws Exception {
        Files.writeString(root.resolve("includes/menu.jspf"), MENU);
        var model = WebAppModel.builder("/").initializer((types, ctx) -> {
            var filter = ctx.addFilter("async", new AsyncDispatching());
            filter.setAsyncSupported(true);
            filter.addMappingForUrlPatterns(java.util.EnumSet.of(DispatcherType.REQUEST), false, "/includes/*");
        }).build();
        String chosen = "/includes/header.jspf?to=/includes/menu.jspf";

        var responses = get(model, engine(), FRAGMENT, chosen);

        assertNotFound(responses, FRAGMENT);
        assertEquals(MENU, responses.get(chosen).body());
    }

    /** Without a {@code file:} URL nothing checks the case of a name: the extension is matched whatever its case. */
    @Test
    void aPageSourceIsRefusedWhateverTheCaseOfItsExtension() throws Exception {
        Files.writeString(root.resolve("includes/HEADER.JSPF"), SOURCE);
        Files.writeString(root.resolve(".jsp"), SOURCE);
        Files.writeString(root.resolve("includes/notes.txt"), "TXT");
        fileUrls = false;

        var responses = get(WebAppModel.builder("/").build(), null, "/includes/HEADER.JSPF", "/.jsp",
                "/includes/notes.txt");

        assertNotFound(responses, "/includes/HEADER.JSPF", "/.jsp");
        assertEquals("TXT", responses.get("/includes/notes.txt").body(), "the provider serves the other files");
    }

    @Test
    void aServletNamedJspIsReportedOnceWithAnEngine() throws Exception {
        try (var logs = LogCapture.of(WebAppDeployer.class.getName())) {
            get(WebAppModel.builder("/").servlet(servletNamedJsp()).build(), engine());

            var warnings = logs.warnings().stream().filter(w -> w.contains("named 'jsp'")).toList();
            assertEquals(1, warnings.size(), () -> String.valueOf(logs.warnings()));
            assertTrue(warnings.getFirst().contains("404") && warnings.getFirst().contains("rename"),
                    warnings::getFirst);
        }
    }

    @Test
    void theEnginesOwnServletIsNotReported() throws Exception {
        try (var logs = LogCapture.of(WebAppDeployer.class.getName())) {
            get(WebAppModel.builder("/").build(), engine());

            assertTrue(logs.warnings().stream().noneMatch(w -> w.contains("named 'jsp'")),
                    () -> String.valueOf(logs.warnings()));
        }
    }

    /** A {@code jsp-config} with one {@code jsp-property-group} on {@code patterns}. */
    private static jakarta.servlet.descriptor.JspConfigDescriptor propertyGroup(String... patterns) throws Exception {
        var urls = new StringBuilder();
        for (String pattern : patterns) urls.append("<url-pattern>").append(pattern).append("</url-pattern>");
        String webXml = """
                <web-app>
                  <jsp-config>
                    <jsp-property-group>%s</jsp-property-group>
                  </jsp-config>
                </web-app>
                """.formatted(urls);
        return io.vidocq.jakartaee.foy.internal.webxml.WebXmlParser.parse(new java.io.ByteArrayInputStream(
                webXml.getBytes(java.nio.charset.StandardCharsets.UTF_8))).jspConfigDescriptor();
    }
}
