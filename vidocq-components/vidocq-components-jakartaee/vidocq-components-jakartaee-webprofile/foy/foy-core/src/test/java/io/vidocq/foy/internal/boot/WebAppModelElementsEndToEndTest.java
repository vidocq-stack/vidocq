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
import io.vidocq.foy.internal.webxml.WebAppDescriptor;
import io.vidocq.foy.internal.webxml.WebXmlParser;
import io.vidocq.foy.internal.container.VidocqServletContext;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.annotation.MultipartConfig;
import jakarta.servlet.SessionTrackingMode;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Descriptor elements carried by {@link WebAppModel} and applied by the deployer. */
class WebAppModelElementsEndToEndTest {

    public static class Probe extends HttpServlet {
        @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            var ctx = req.getServletContext();
            var cc = ctx.getSessionCookieConfig();
            String cookieState;
            try {
                cc.setName("LATE");
                cookieState = "mutable";
            } catch (IllegalStateException _) {
                cookieState = "readonly";
            }
            resp.getWriter().write(String.join("|",
                    String.valueOf(ctx.getMimeType("a.FOO")),
                    String.valueOf(ctx.getMimeType("a.html")),
                    String.valueOf(req.getCharacterEncoding()),
                    String.valueOf(resp.getCharacterEncoding()),
                    cc.getName(), String.valueOf(cc.isHttpOnly()), cookieState,
                    String.valueOf(ctx.getEffectiveSessionTrackingModes()),
                    String.valueOf(ctx.getDefaultSessionTrackingModes())));
        }
    }

    public static class Multipart extends HttpServlet {}

    public static class Disabled extends HttpServlet {
        public Disabled() { throw new AssertionError("a disabled servlet must not be instantiated"); }
    }

    private static final String WEB_XML = """
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
              <request-character-encoding>UTF-8</request-character-encoding>
              <response-character-encoding>ISO-8859-1</response-character-encoding>
              <default-context-path>/dflt</default-context-path>
              <deny-uncovered-http-methods/>
              <welcome-file-list><welcome-file>index.html</welcome-file></welcome-file-list>
              <mime-mapping><extension>foo</extension><mime-type>application/x-foo</mime-type></mime-mapping>
              <env-entry><env-entry-name>StringValue</env-entry-name>
                <env-entry-type>java.lang.String</env-entry-type>
                <env-entry-value>something</env-entry-value></env-entry>
              <security-role><role-name>admin</role-name></security-role>
              <servlet><servlet-name>probe</servlet-name><servlet-class>%s</servlet-class></servlet>
              <servlet><servlet-name>mp</servlet-name><servlet-class>%s</servlet-class>
                <multipart-config><location>/tmp/up</location><max-file-size>100</max-file-size>
                  <max-request-size>200</max-request-size><file-size-threshold>10</file-size-threshold>
                </multipart-config>
              </servlet>
              <servlet><servlet-name>off</servlet-name><servlet-class>%s</servlet-class>
                <enabled>false</enabled></servlet>
              <servlet-mapping><servlet-name>probe</servlet-name><url-pattern>/probe</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>mp</servlet-name><url-pattern>/mp</url-pattern></servlet-mapping>
              <servlet-mapping><servlet-name>off</servlet-name><url-pattern>/off</url-pattern></servlet-mapping>
              <session-config>
                <cookie-config><name>MYSESSION</name><http-only>true</http-only></cookie-config>
                <tracking-mode>COOKIE</tracking-mode>
              </session-config>
            </web-app>""".formatted(Probe.class.getName(), Multipart.class.getName(), Disabled.class.getName());

    private Server server;
    private Deployment deployment;
    private int port;

    @AfterEach
    void tearDown() {
        if (deployment != null) deployment.close();
        if (server != null) server.stop();
    }

    private WebAppModel model() throws Exception {
        var d = WebXmlParser.parse(new ByteArrayInputStream(WEB_XML.getBytes(StandardCharsets.UTF_8)));
        var b = WebAppModel.builder("/");
        DescriptorMerger.merge(d, DescriptorMerger.AnnotatedComponents.none(),
                ComponentFactory.reflective(getClass().getClassLoader()), b);
        return b.build();
    }

    private void deploy(WebAppModel model) {
        deployment = WebAppDeployer.deploy(model, DeployOptions.defaults(getClass().getClassLoader()));
        var r = io.vidocq.foy.internal.TestServerLauncherAccess.start(deployment.handler());
        server = r.server();
        port = r.port();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void modelCarriesTheNewElements() throws Exception {
        var m = model();
        assertEquals(List.of("index.html"), m.welcomeFiles());
        assertEquals("application/x-foo", m.mimeMappings().get("foo"));
        assertEquals("UTF-8", m.requestCharacterEncoding());
        assertEquals("ISO-8859-1", m.responseCharacterEncoding());
        assertEquals("/dflt", m.defaultContextPath());
        assertTrue(m.denyUncoveredHttpMethods());
        assertEquals("MYSESSION", m.cookieConfig().name());
        assertEquals(Set.of(SessionTrackingMode.COOKIE), m.trackingModes());
        assertEquals(List.of("admin"), m.securityRoles());
        ServletDecl mp = m.servlets().stream().filter(s -> s.name().equals("mp")).findFirst().orElseThrow();
        MultipartConfigElement e = mp.multipartConfig();
        assertEquals("/tmp/up", e.getLocation());
        assertEquals(100, e.getMaxFileSize());
        assertEquals(200, e.getMaxRequestSize());
        assertEquals(10, e.getFileSizeThreshold());
        ServletDecl off = m.servlets().stream().filter(s -> s.name().equals("off")).findFirst().orElseThrow();
        assertFalse(off.enabled());
        assertEquals(List.of(new WebAppDescriptor.EnvEntryDef("StringValue", "java.lang.String", "something")),
                m.envEntries());
    }

    @Test
    void envEntriesReachTheDeployedContext() throws Exception {
        deploy(model());
        var ctx = (VidocqServletContext) deployment.servletContext();
        assertEquals(List.of(new WebAppDescriptor.EnvEntryDef("StringValue", "java.lang.String", "something")),
                ctx.envEntries());
    }

    @Test
    void runtimeAppliesTheElements() throws Exception {
        deploy(model());
        assertEquals("application/x-foo|text/html|UTF-8|ISO-8859-1|MYSESSION|true|readonly|[COOKIE]|[COOKIE]",
                get("/probe").body());
    }

    @Test
    void disabledServletIsDeclaredButNeitherInstantiatedNorMapped() throws Exception {
        deploy(model());
        assertEquals(404, get("/off").statusCode());
        assertNotNull(deployment.servletContext().getServletRegistration("off"));
    }

    // ---- fix round 1 ----

    public static class SessionServlet extends HttpServlet {
        @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            var session = req.getSession(true);
            resp.getWriter().write(session.getId() + "|" + session.isNew());
        }
    }

    public static class EncodingServlet extends HttpServlet {
        @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            var ctx = req.getServletContext();
            String late;
            try {
                ctx.setRequestCharacterEncoding("UTF-8");
                late = "mutable";
            } catch (IllegalStateException _) {
                late = "readonly";
            }
            resp.getWriter().write(ctx.getRequestCharacterEncoding() + "|" + ctx.getResponseCharacterEncoding()
                    + "|" + late + "|" + req.getCharacterEncoding() + "|" + ctx.getMimeType("noext")
                    + "|" + ctx.getMimeType("trailing.") + "|" + ctx.getMimeType("a.PNG"));
        }
    }

    @MultipartConfig(location = "/ann", maxFileSize = 1)
    public static class AnnotatedMultipart extends HttpServlet {}

    public static class DynClaimer implements ServletContextListener {
        static volatile Set<String> conflicts;
        @Override public void contextInitialized(ServletContextEvent e) {
            var reg = e.getServletContext().addServlet("dyn", Probe.class);
            conflicts = reg == null ? Set.of("null-registration") : Set.copyOf(reg.addMapping("/off"));
        }
    }

    private static final String HEAD = "<web-app xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"6.1\">";

    private WebAppModel modelOf(String xml) throws Exception {
        var d = WebXmlParser.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        var b = WebAppModel.builder("/");
        DescriptorMerger.merge(d, DescriptorMerger.AnnotatedComponents.none(),
                ComponentFactory.reflective(getClass().getClassLoader()), b);
        return b.build();
    }

    private String servletXml(String name, Class<?> type, String pattern) {
        return "<servlet><servlet-name>" + name + "</servlet-name><servlet-class>" + type.getName()
                + "</servlet-class></servlet><servlet-mapping><servlet-name>" + name
                + "</servlet-name><url-pattern>" + pattern + "</url-pattern></servlet-mapping>";
    }

    @Test
    void sessionCookieHonoursTheDescriptorConfigAndIsReadBack() throws Exception {
        deploy(modelOf(HEAD + servletXml("s", SessionServlet.class, "/s")
                + "<session-config><cookie-config><name>MYSESSION</name><path>/custom</path>"
                + "<http-only>false</http-only></cookie-config></session-config></web-app>"));
        var first = get("/s");
        String setCookie = first.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(setCookie.startsWith("MYSESSION="), setCookie);
        assertTrue(setCookie.contains("Path=/custom"), setCookie);
        assertFalse(setCookie.contains("HttpOnly"), setCookie);
        String id = first.body().split("\\|", -1)[0];
        var second = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/s"))
                        .header("Cookie", "MYSESSION=" + id).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(id + "|false", second.body());
    }

    public static class SameSiteServlet extends HttpServlet {
        @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            req.getSession(true);
            resp.getWriter().write(String.valueOf(req.getServletContext().getSessionCookieConfig()
                    .getAttribute("SameSite")));
        }
    }

    /**
     * A descriptor attribute named in another case than the reader asks for is the same attribute
     * (BUG-20261216-01): the cookie carried it, but {@code getAttribute("SameSite")} answered {@code null}, so a
     * component that follows the session cookie's {@code SameSite} fell back to a weaker value.
     */
    @Test
    void aDescriptorAttributeIsReadBackWhateverItsCase() throws Exception {
        deploy(modelOf(HEAD + servletXml("s", SameSiteServlet.class, "/s")
                + "<session-config><cookie-config><attribute><attribute-name>samesite</attribute-name>"
                + "<attribute-value>Strict</attribute-value></attribute></cookie-config></session-config>"
                + "</web-app>"));
        var response = get("/s");
        assertEquals("Strict", response.body());
        String setCookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(setCookie.contains("SameSite=Strict"), setCookie);
        assertFalse(setCookie.contains("SameSite=Lax"), setCookie);
    }

    /** A descriptor cookie name the cookie cannot carry stops the deployment instead of failing every response. */
    @Test
    void anInvalidDescriptorCookieNameStopsTheDeployment() throws Exception {
        var model = modelOf(HEAD + servletXml("s", SessionServlet.class, "/s")
                + "<session-config><cookie-config><name>MY SESSION</name></cookie-config></session-config>"
                + "</web-app>");
        var failure = assertThrows(IllegalArgumentException.class, () -> deploy(model));
        assertTrue(failure.getMessage().contains("<cookie-config><name>"), failure.getMessage());
        assertTrue(failure.getMessage().contains("\"MY SESSION\""), failure.getMessage());
    }

    private String sessionCookieWith(String cookieConfig) throws Exception {
        deploy(modelOf(HEAD + servletXml("s", SessionServlet.class, "/s")
                + "<session-config><cookie-config>" + cookieConfig + "</cookie-config></session-config></web-app>"));
        return get("/s").headers().firstValue("Set-Cookie").orElseThrow();
    }

    private static String httpOnlyAttribute(String value) {
        return "<attribute><attribute-name>HttpOnly</attribute-name><attribute-value>" + value
                + "</attribute-value></attribute>";
    }

    /**
     * A descriptor {@code HttpOnly} attribute sets the flag (BUG-20261216-01): kept as a plain attribute, its value
     * {@code true} replaced the cookie's flag and the session cookie went out without {@code HttpOnly}.
     */
    @Test
    void aDescriptorHttpOnlyAttributeKeepsTheCookieHttpOnly() throws Exception {
        String setCookie = sessionCookieWith(httpOnlyAttribute("true"));
        assertTrue(setCookie.contains("; HttpOnly"), setCookie);
        assertFalse(setCookie.contains("HttpOnly="), setCookie);
    }

    @Test
    void aDescriptorHttpOnlyAttributeFalseTurnsTheFlagOff() throws Exception {
        String setCookie = sessionCookieWith(httpOnlyAttribute("false"));
        assertFalse(setCookie.contains("HttpOnly"), setCookie);
    }

    public static class HttpOnlyByAttribute implements ServletContextListener {
        @Override public void contextInitialized(ServletContextEvent e) {
            var config = e.getServletContext().getSessionCookieConfig();
            // The setter turns the default flag off, then the attribute turns it on again.
            config.setHttpOnly(!config.isHttpOnly());
            config.setAttribute("httponly", "true");
        }
    }

    @Test
    void aProgrammaticHttpOnlyAttributeKeepsTheCookieHttpOnly() throws Exception {
        deploy(modelOf(HEAD + "<listener><listener-class>" + HttpOnlyByAttribute.class.getName()
                + "</listener-class></listener>" + servletXml("s", SessionServlet.class, "/s") + "</web-app>"));
        String setCookie = get("/s").headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(setCookie.contains("; HttpOnly"), setCookie);
        assertFalse(setCookie.contains("HttpOnly="), setCookie);
    }

    /** A {@code <jsp-file>} servlet keeps its descriptor {@code <multipart-config>} (BUG-20261216-01). */
    @Test
    void aJspFileServletKeepsItsMultipartConfig() throws Exception {
        var model = modelOf(HEAD + "<servlet><servlet-name>page</servlet-name><jsp-file>/page.jsp</jsp-file>"
                + "<multipart-config><max-file-size>100</max-file-size></multipart-config></servlet>"
                + "<servlet-mapping><servlet-name>page</servlet-name><url-pattern>/page</url-pattern>"
                + "</servlet-mapping></web-app>");
        ServletDecl page = model.servlets().getFirst();
        assertNotNull(page.multipartConfig());
        assertEquals(100, page.multipartConfig().getMaxFileSize());

        deploy(model);
        var registered = deployment.servletContext().multipartConfig("page");
        assertNotNull(registered);
        assertEquals(100, registered.getMaxFileSize());
    }

    /**
     * A disabled {@code <jsp-file>} servlet is declared like a disabled {@code <servlet-class>} one, with its
     * run-as role reported (BUG-20261216-01).
     */
    @Test
    void aDisabledJspFileServletIsDeclaredWithItsRunAs() throws Exception {
        deploy(modelOf(HEAD + "<servlet><servlet-name>page</servlet-name><jsp-file>/page.jsp</jsp-file>"
                + "<enabled>false</enabled><run-as><role-name>batch</role-name></run-as></servlet>"
                + "<servlet-mapping><servlet-name>page</servlet-name><url-pattern>/page</url-pattern>"
                + "</servlet-mapping><security-role><role-name>batch</role-name></security-role></web-app>"));
        var registration = deployment.servletContext().getServletRegistration("page");
        assertNotNull(registration);
        assertEquals("batch", registration.getRunAsRole());
        assertNull(registration.getClassName());
        assertEquals(404, get("/page").statusCode());
    }

    @Test
    void defaultSessionCookieIsStillJsessionidHttpOnlyAtRoot() throws Exception {
        deploy(modelOf(HEAD + servletXml("s", SessionServlet.class, "/s") + "</web-app>"));
        String setCookie = get("/s").headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(setCookie.startsWith("JSESSIONID="), setCookie);
        assertTrue(setCookie.contains("Path=/"), setCookie);
        assertTrue(setCookie.contains("HttpOnly"), setCookie);
    }

    @Test
    void unconfiguredEncodingsAreNullSettersAreReadOnlyAfterInitAndMimeEdgesAreNull() throws Exception {
        deploy(modelOf(HEAD + servletXml("e", EncodingServlet.class, "/e") + "</web-app>"));
        assertEquals("null|null|readonly|null|null|null|image/png", get("/e").body());
    }

    @Test
    void contextEncodingSettersAcceptAndClearBeforeInitialisation() {
        var ctx = new VidocqServletContext("/");
        ctx.setRequestCharacterEncoding("UTF-16");
        assertEquals("UTF-16", ctx.getRequestCharacterEncoding());
        ctx.setRequestCharacterEncoding((String) null);
        assertNull(ctx.getRequestCharacterEncoding());
        ctx.setResponseCharacterEncoding(StandardCharsets.UTF_8);
        assertEquals("UTF-8", ctx.getResponseCharacterEncoding());
        ctx.setResponseCharacterEncoding((Charset) null);
        assertNull(ctx.getResponseCharacterEncoding());
        ctx.markInitialized();
        assertThrows(IllegalStateException.class, () -> ctx.setResponseCharacterEncoding("UTF-8"));
        assertThrows(IllegalStateException.class, () -> ctx.setRequestCharacterEncoding("UTF-8"));
    }

    public static class EchoCharset extends HttpServlet {
        @Override protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write(String.valueOf(req.getCharacterEncoding()));
        }
    }

    private HttpResponse<String> post(String path, String contentType) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", contentType)
                        .POST(HttpRequest.BodyPublishers.ofString("x")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void clientCharsetBeatsTheRequestDefaultAndDefaultFillsTheGap() throws Exception {
        deploy(modelOf(HEAD + "<request-character-encoding>UTF-16</request-character-encoding>"
                + servletXml("c", EchoCharset.class, "/c") + "</web-app>"));
        assertEquals("ISO-8859-1", post("/c", "text/plain; charset=ISO-8859-1").body());
        assertEquals("UTF-16", post("/c", "text/plain").body());
    }

    @Test
    void descriptorMultipartConfigBeatsTheClassAnnotation() throws Exception {
        var plain = modelOf(HEAD + servletXml("a", AnnotatedMultipart.class, "/a") + "</web-app>");
        assertEquals("/ann", plain.servlets().get(0).multipartConfig().getLocation());
        var overridden = modelOf(HEAD + "<servlet><servlet-name>a</servlet-name><servlet-class>"
                + AnnotatedMultipart.class.getName() + "</servlet-class><multipart-config><location>/xml</location>"
                + "<max-file-size>5</max-file-size></multipart-config></servlet></web-app>");
        var e = overridden.servlets().get(0).multipartConfig();
        assertEquals("/xml", e.getLocation());
        assertEquals(5, e.getMaxFileSize());
    }

    @Test
    void disabledServletKeepsItsUrlPatternsReserved() throws Exception {
        var m = WebAppModel.builder("/");
        modelOf(WEB_XML).servlets().forEach(m::servlet);
        m.listener(new WebAppModel.ListenerDecl(DynClaimer.class, DynClaimer::new));
        deploy(m.build());
        assertEquals(Set.of("/off"), DynClaimer.conflicts);
    }
}
