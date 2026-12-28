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
package io.vidocq.foy.websocket.it;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.CloseReason;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The deployment and the handshake of WEBSOCKET.md section 5.3 on a real Foy and Chappe: the
 * container published by the initializer, the filter on {@code /*}, the configurator calls, the
 * origin policy and the session data, with the JDK client (or a raw socket where the test reads
 * the response head itself).
 */
@Timeout(60)
class HandshakeEndToEndTest {

    private static final String ALLOWED_ORIGINS = "io.vidocq.foy.websocket.allowed-origins";
    private static final String SETTING_NAME = ALLOWED_ORIGINS + ".setting-name";
    private static final String SAME_SCHEME = "io.vidocq.foy.websocket.require-same-scheme";
    private static final String HTTP_SESSION_ID = "test.httpSessionId";
    private static final long WAIT = 5;
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static final String SECURED = """
            <security-constraint>
              <web-resource-collection><web-resource-name>rooms</web-resource-name>
                <url-pattern>/secured/*</url-pattern></web-resource-collection>
              <auth-constraint><role-name>member</role-name></auth-constraint>
            </security-constraint>
            <login-config><auth-method>BASIC</auth-method></login-config>
            <security-role><role-name>member</role-name></security-role>""";
    /** {@link #SECURED} under FORM: the HTTP session holds the login. */
    private static final String SECURED_FORM = """
            <security-constraint>
              <web-resource-collection><web-resource-name>rooms</web-resource-name>
                <url-pattern>/secured/*</url-pattern></web-resource-collection>
              <auth-constraint><role-name>member</role-name></auth-constraint>
            </security-constraint>
            <login-config><auth-method>FORM</auth-method><form-login-config>
              <form-login-page>/login.html</form-login-page><form-error-page>/error.html</form-error-page>
            </form-login-config></login-config>
            <security-role><role-name>member</role-name></security-role>""";
    private static final String BASIC_ALICE =
            "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));

    /** The sessions {@link RecordingEndpoint} opened, in order. */
    static final BlockingQueue<Session> SESSIONS = new LinkedBlockingQueue<>();
    /** How many {@link EchoEndpoint} instances were created. */
    static final AtomicInteger INSTANCES = new AtomicInteger();
    /** The reasons {@link WatchedEndpoint#onClose} heard, in order. */
    static final BlockingQueue<CloseReason> CLOSES = new LinkedBlockingQueue<>();

    private WebSocketTestServer server;

    @BeforeEach
    void reset() {
        SESSIONS.clear();
        CLOSES.clear();
        INSTANCES.set(0);
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    // ---------------------------------------------------------------- endpoints and configurators

    /** Echoes every text message; counts its instances. */
    public static class EchoEndpoint extends Endpoint {
        public EchoEndpoint() {
            INSTANCES.incrementAndGet();
        }

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            session.addMessageHandler(String.class, text -> send(session, text));
        }
    }

    /** An echo endpoint that hands its session to the test. */
    public static final class RecordingEndpoint extends EchoEndpoint {
        @Override
        public void onOpen(Session session, EndpointConfig config) {
            super.onOpen(session, config);
            SESSIONS.add(session);
        }
    }

    /** A recording endpoint that also hands the test the reason its {@code onClose} heard. */
    public static final class WatchedEndpoint extends EchoEndpoint {
        @Override
        public void onOpen(Session session, EndpointConfig config) {
            super.onOpen(session, config);
            SESSIONS.add(session);
        }

        @Override
        public void onClose(Session session, CloseReason closeReason) {
            CLOSES.add(closeReason);
        }
    }

    /** Sends what its configurator paired with it, as soon as it opens. */
    public static final class PairedEndpoint extends Endpoint {
        private final String paired;

        PairedEndpoint(String paired) {
            this.paired = paired;
        }

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            send(session, paired);
        }
    }

    /**
     * Pairs {@code modifyHandshake} and {@code getEndpointInstance} through a {@code ThreadLocal}, as
     * Atmosphere's configurator does: both calls must run on the same thread, for the same handshake.
     */
    public static final class PairingConfigurator extends ServerEndpointConfig.Configurator {
        private static final ThreadLocal<String> PAIRED = new ThreadLocal<>();

        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request, HandshakeResponse response) {
            PAIRED.set(request.getRequestURI().getPath() + " on " + Thread.currentThread().threadId());
        }

        @Override
        public <T> T getEndpointInstance(Class<T> endpointClass) {
            String paired = PAIRED.get();
            PAIRED.remove();
            return endpointClass.cast(new PairedEndpoint(paired + " / " + Thread.currentThread().threadId()));
        }
    }

    /**
     * Reports the HTTP session id its configurator stored, as the configuration given to
     * {@code onOpen} and the session's user properties hold it: when it opens, then in reply to
     * every message ({@code "<config value>|<session value>"}).
     */
    public static final class UserPropertiesEndpoint extends Endpoint {
        private EndpointConfig openConfig;

        @Override
        public void onOpen(Session session, EndpointConfig config) {
            openConfig = config;
            send(session, report(session));
            session.addMessageHandler(String.class, text -> send(session, report(session)));
        }

        private String report(Session session) {
            return openConfig.getUserProperties().get(HTTP_SESSION_ID) + "|"
                    + session.getUserProperties().get(HTTP_SESSION_ID);
        }
    }

    /** Hands the HTTP session of the handshake to its endpoint; the endpoint instance is the container's. */
    public static final class HttpSessionConfigurator extends ServerEndpointConfig.Configurator {
        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request, HandshakeResponse response) {
            var httpSession = (HttpSession) request.getHttpSession();
            sec.getUserProperties().put(HTTP_SESSION_ID, httpSession == null ? "no session" : httpSession.getId());
        }
    }

    /** Adds a header to the 101. */
    public static final class HeaderConfigurator extends ServerEndpointConfig.Configurator {
        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request, HandshakeResponse response) {
            response.getHeaders().put("X-Handshake", List.of("modified"));
        }
    }

    /** Accepts every origin for its endpoint. */
    public static final class AnyOriginConfigurator extends ServerEndpointConfig.Configurator {
        @Override
        public boolean checkOrigin(String originHeaderValue) {
            return true;
        }
    }

    /** Refuses every origin for its endpoint. */
    public static final class RefusingConfigurator extends ServerEndpointConfig.Configurator {
        @Override
        public boolean checkOrigin(String originHeaderValue) {
            return false;
        }
    }

    /** Not an {@code Endpoint}, and not annotated either. */
    public static final class NotAnEndpoint {
    }

    // ---------------------------------------------------------------- servlets and filters

    /** Answers 200 with a fixed body. */
    public static final class PlainServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write("plain");
        }
    }

    /** Creates the HTTP session and answers its id. */
    public static final class LoginServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write(req.getSession(true).getId());
        }
    }

    /**
     * Logs alice in with {@code HttpServletRequest.login}, which under FORM keeps the login in the HTTP session it
     * creates, and answers its id; with the parameter {@code short}, the session's inactive interval is one second.
     */
    public static final class SignInServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            req.login("alice", "secret");
            HttpSession session = req.getSession(true);
            if (req.getParameter("short") != null) {
                session.setMaxInactiveInterval(1);
            }
            resp.getWriter().write(session.getId());
        }
    }

    /** Changes the id of the HTTP session of the request, and answers the new one. */
    public static final class RotatingServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write(req.changeSessionId());
        }
    }

    /** Invalidates the HTTP session of the handshake while it runs: the session is over before it opens. */
    public static final class InvalidatingConfigurator extends ServerEndpointConfig.Configurator {
        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request, HandshakeResponse response) {
            ((HttpSession) request.getHttpSession()).invalidate();
        }
    }

    /** Invalidates the HTTP session of the request, as a logout page does; answers whether there was one. */
    public static final class InvalidatingServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            HttpSession session = req.getSession(false);
            if (session != null) {
                session.invalidate();
            }
            resp.getWriter().write(session == null ? "none" : "invalidated");
        }
    }

    /**
     * Logs the caller out with {@code HttpServletRequest.logout()}, which keeps the HTTP session; with the parameter
     * {@code invalidate}, then invalidates it.
     */
    public static final class SignOutServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            req.logout();
            HttpSession session = req.getSession(false);
            if (session != null && req.getParameter("invalidate") != null) {
                session.invalidate();
            }
            resp.getWriter().write(session == null ? "none" : "out");
        }
    }

    /** An application session listener that fails on every end of a session. */
    public static final class FailingSessionListener implements HttpSessionListener {
        @Override
        public void sessionDestroyed(HttpSessionEvent se) {
            throw new IllegalStateException("an application listener failed");
        }
    }

    /** Answers whether the request has an HTTP session: a request after its expiry ends it. */
    public static final class SessionCheckServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write(req.getSession(false) == null ? "none" : "live");
        }
    }

    /** Answers from an async cycle, as Atmosphere's long-polling fallback does. */
    public static final class AsyncServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            AsyncContext async = req.startAsync();
            async.getResponse().getWriter().write("async");
            async.complete();
        }
    }

    /** Upgrades its request itself, through {@code ServerContainer.upgradeHttpToWebSocket}. */
    public static final class UpgradingServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
            var config = ServerEndpointConfig.Builder.create(RecordingEndpoint.class, "/upgrade").build();
            try {
                container(getServletContext()).upgradeHttpToWebSocket(req, resp, config, Map.of("room", "servlet"));
            } catch (DeploymentException e) {
                throw new ServletException(e);
            }
        }
    }

    /** Creates the HTTP session of every request, before the WebSocket filter runs. */
    public static final class SessionFilter implements Filter {
        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            ((HttpServletRequest) request).getSession(true);
            chain.doFilter(request, response);
        }
    }

    // ---------------------------------------------------------------- tests

    @Test
    void anEndpointAddedByAListenerEchoesThroughAFiveLevelTemplate() throws Exception {
        server = WebSocketTestServer.start(endpoints(config(EchoEndpoint.class,
                "/{path0}/{path1}/{path2}/{path3}/{path4}")));
        var client = new Client();

        WebSocket ws = client.connect("/a/b/c/d/e");
        ws.sendText("hello", true).get(WAIT, SECONDS);

        assertEquals("hello", client.next());
    }

    @Test
    void anAtmosphereStyleConfiguratorPairsItsCallsThroughAThreadLocal() throws Exception {
        server = WebSocketTestServer.start(endpoints(ServerEndpointConfig.Builder
                .create(PairedEndpoint.class, "/paired").configurator(new PairingConfigurator()).build()));
        var client = new Client();

        client.connect("/paired");

        String paired = client.next();
        assertTrue(paired.matches("/paired on (\\d+) / \\1"), paired);
    }

    @Test
    void theHandshakeSeesTheHttpSession() throws Exception {
        server = WebSocketTestServer.start(sessionAwareEndpoint(httpSessionConfig()));
        HttpResponse<String> login = login();
        var client = new Client();

        client.connect("/session", "Cookie", cookie(login));

        assertEquals(login.body() + "|" + login.body(), client.next());
    }

    @Test
    void theUserPropertiesArePerConnection() throws Exception {
        ServerEndpointConfig registered = httpSessionConfig();
        server = WebSocketTestServer.start(sessionAwareEndpoint(registered));
        HttpResponse<String> alice = login();
        HttpResponse<String> bob = login();
        var first = new Client();
        var second = new Client();

        WebSocket aliceSocket = first.connect("/session", "Cookie", cookie(alice));
        String aliceAtOpen = first.next();
        second.connect("/session", "Cookie", cookie(bob));
        String bobAtOpen = second.next();
        aliceSocket.sendText("after the second handshake", true).get(WAIT, SECONDS);

        assertEquals(alice.body() + "|" + alice.body(), aliceAtOpen);
        assertEquals(bob.body() + "|" + bob.body(), bobAtOpen);
        assertEquals(alice.body() + "|" + alice.body(), first.next(), "the first connection keeps its own value");
        assertEquals(Map.of(), registered.getUserProperties(), "a handshake never writes the registered config");
    }

    @Test
    void aContextPathAndAQueryStringReachTheSession() throws Exception {
        server = WebSocketTestServer.builder(onStart(ctx -> {
            // As Vaadin: a servlet on /*, so the servlet path is empty and the path info holds the path.
            ctx.addServlet("vaadin", new PlainServlet()).addMapping("/*");
            container(ctx).addEndpoint(config(RecordingEndpoint.class, "/{path0}/{path1}"));
        })).contextPath("/ctx").start();

        new Client().connect("/ctx/VAADIN/push?v-uiId=0&X-Atmosphere-Transport=websocket");

        Session session = nextSession();
        URI uri = session.getRequestURI();
        assertEquals("ws", uri.getScheme());
        assertEquals("/ctx/VAADIN/push", uri.getPath());
        assertEquals("v-uiId=0&X-Atmosphere-Transport=websocket", uri.getQuery());
        assertEquals("v-uiId=0&X-Atmosphere-Transport=websocket", session.getQueryString());
        assertEquals(List.of("0"), session.getRequestParameterMap().get("v-uiId"));
        assertEquals(Map.of("path0", "VAADIN", "path1", "push"), session.getPathParameters());
    }

    @Test
    void anAsyncServletBehindTheFilterStillStartsAsync() throws Exception {
        server = WebSocketTestServer.start(onStart(ctx -> {
            var registration = ctx.addServlet("async", new AsyncServlet());
            registration.setAsyncSupported(true);
            registration.addMapping("/async");
        }));

        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(server.uri("http", "/async")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("async", response.body());
    }

    @Test
    void aRequestMatchingNoEndpointPassesThrough() throws Exception {
        server = WebSocketTestServer.start(onStart(ctx -> {
            ctx.addServlet("plain", new PlainServlet()).addMapping("/plain");
            container(ctx).addEndpoint(config(EchoEndpoint.class, "/ws"));
        }));

        assertEquals(200, refusedStatus(new Client().attempt("/plain")));
    }

    @Test
    void anotherOriginIs403AndLogged() throws Exception {
        server = WebSocketTestServer.start(endpoints(config(EchoEndpoint.class, "/ws")));

        try (var warnings = new LogLines(LogLines.FOY_WEBSOCKET, Level.WARNING)) {
            String head = RawHandshake.send(server.port(), "/ws", "Origin: http://evil.example");

            assertTrue(head.startsWith("HTTP/1.1 403 "), head);
            assertTrue(head.toLowerCase(Locale.ROOT).contains("\r\ncontent-length: 0\r\n"), head);
            assertTrue(warnings.messages().stream()
                    .anyMatch(m -> m.contains("http://evil.example") && m.contains(ALLOWED_ORIGINS)
                            && !m.contains("another scheme")),
                    warnings.messages()::toString);
        }
        assertEquals(0, INSTANCES.get());
    }

    @Test
    void aRefusalLogsAtMostAFixedPrefixOfTheOriginAndOfThePath() throws Exception {
        server = WebSocketTestServer.start(endpoints(config(EchoEndpoint.class, "/ws")));
        String longOrigin = "http://" + "\u00e9".repeat(4000) + ".example";

        try (var warnings = new LogLines(LogLines.FOY_WEBSOCKET, Level.WARNING)) {
            String head = RawHandshake.send(server.port(), "/ws", "Origin: " + longOrigin);

            assertTrue(head.startsWith("HTTP/1.1 403 "), head);
            assertEquals(1, warnings.messages().size(), warnings.messages()::toString);
            assertTrue(warnings.messages().get(0).length() < 1024, () -> "" + warnings.messages().get(0).length());
        }
    }

    @Test
    void repeatedRefusalsLogOneWarningAndTheRestAtDebug() throws Exception {
        server = WebSocketTestServer.start(endpoints(config(EchoEndpoint.class, "/ws")));

        try (var warnings = new LogLines(LogLines.FOY_WEBSOCKET, Level.WARNING);
             var debug = new LogLines(LogLines.FOY_WEBSOCKET, Level.FINE)) {
            for (int i = 0; i < 3; i++) {
                String head = RawHandshake.send(server.port(), "/ws", "Origin: http://evil" + i + ".example");
                assertTrue(head.startsWith("HTTP/1.1 403 "), head);
            }

            assertEquals(1, warnings.messages().size(), warnings.messages()::toString);
            assertTrue(warnings.messages().get(0).contains("http://evil0.example"), warnings.messages()::toString);
            assertEquals(2, debug.messages().stream().filter(m -> m.contains("refused (403)")).count(),
                    debug.messages()::toString);
        }
    }

    @Test
    void theRefusalNamesTheSettingTheRuntimeReports() throws Exception {
        server = WebSocketTestServer.builder(endpoints(config(EchoEndpoint.class, "/ws")))
                .initParameter(ALLOWED_ORIGINS, "https://admin.example.com")
                .initParameter(SETTING_NAME, "app.ws.origins").start();

        try (var warnings = new LogLines(LogLines.FOY_WEBSOCKET, Level.WARNING)) {
            String head = RawHandshake.send(server.port(), "/ws", "Origin: http://evil.example");

            assertTrue(head.startsWith("HTTP/1.1 403 "), head);
            assertTrue(warnings.messages().stream()
                    .anyMatch(m -> m.contains("http://evil.example") && m.contains("listed in app.ws.origins ")
                            && !m.contains(ALLOWED_ORIGINS)),
                    warnings.messages()::toString);
        }
    }

    @Test
    void aMalformedEntryNamesTheSettingTheRuntimeReports() {
        var builder = WebSocketTestServer.builder(endpoints())
                .initParameter(ALLOWED_ORIGINS, "ftp://files.example").initParameter(SETTING_NAME, "app.ws.origins");

        var failure = assertThrows(ServletException.class, builder::start);

        assertTrue(messages(failure).contains("(in app.ws.origins)"), messages(failure));
        assertFalse(messages(failure).contains(ALLOWED_ORIGINS), messages(failure));
    }

    @Test
    void aSettingNameWithAControlCharacterStopsTheDeployment() {
        var builder = WebSocketTestServer.builder(endpoints()).initParameter(SETTING_NAME, "app.ws\norigins");

        var failure = assertThrows(ServletException.class, builder::start);

        assertTrue(messages(failure).contains(SETTING_NAME), messages(failure));
    }

    /**
     * By default the server's own origin must have the connection's scheme: an {@code https://} page of the host
     * is refused on cleartext, and the WARNING says the scheme decided and how to turn the check off.
     */
    @Test
    void theServerOriginOnAnotherSchemeIsRefusedByDefault() throws Exception {
        server = WebSocketTestServer.start(endpoints(config(EchoEndpoint.class, "/ws")));

        try (var warnings = new LogLines(LogLines.FOY_WEBSOCKET, Level.WARNING)) {
            String refused = RawHandshake.send(server.port(), "/ws", "Origin: https://127.0.0.1:" + server.port());
            String opened = RawHandshake.send(server.port(), "/ws", "Origin: http://127.0.0.1:" + server.port());

            assertTrue(refused.startsWith("HTTP/1.1 403 "), refused);
            assertTrue(opened.startsWith("HTTP/1.1 101 "), opened);
            assertTrue(warnings.messages().stream()
                    .anyMatch(m -> m.contains("another scheme than the connection") && m.contains(SAME_SCHEME + "=false")),
                    warnings.messages()::toString);
        }
    }

    /** An application's {@code checkOrigin} that refuses gets no advice to turn the scheme check off. */
    @Test
    void anApplicationRefusalGetsNoSchemeHint() throws Exception {
        server = WebSocketTestServer.start(endpoints(ServerEndpointConfig.Builder.create(EchoEndpoint.class, "/ws")
                .configurator(new RefusingConfigurator()).build()));

        try (var warnings = new LogLines(LogLines.FOY_WEBSOCKET, Level.WARNING)) {
            String origin = "https://127.0.0.1:" + server.port();
            String refused = RawHandshake.send(server.port(), "/ws", "Origin: " + origin);

            assertTrue(refused.startsWith("HTTP/1.1 403 "), refused);
            assertTrue(warnings.messages().stream().anyMatch(m -> m.contains(origin)), warnings.messages()::toString);
            assertTrue(warnings.messages().stream().noneMatch(m -> m.contains("another scheme")),
                    warnings.messages()::toString);
        }
    }

    /** A {@code Host} without a port stands for the default port of the connection's scheme: 80 on cleartext. */
    @Test
    void aPortlessHostIsTheDefaultPortOfTheConnectionsScheme() throws Exception {
        server = WebSocketTestServer.start(endpoints(config(EchoEndpoint.class, "/ws")));

        String opened = RawHandshake.sendWithHost(server.port(), "app.example.com", "/ws",
                "Origin: http://app.example.com");
        String refused = RawHandshake.sendWithHost(server.port(), "app.example.com", "/ws",
                "Origin: https://app.example.com");

        assertTrue(opened.startsWith("HTTP/1.1 101 "), opened);
        assertTrue(refused.startsWith("HTTP/1.1 403 "), refused);
    }

    /** {@code false} compares host and port only: an {@code https://} page of the host opens on cleartext. */
    @Test
    void theSameSchemeParameterFalseLetsTheServerOriginOnAnotherSchemeOpen() throws Exception {
        server = WebSocketTestServer.builder(endpoints(config(EchoEndpoint.class, "/ws")))
                .initParameter(SAME_SCHEME, "false").start();

        String opened = RawHandshake.send(server.port(), "/ws", "Origin: https://127.0.0.1:" + server.port());

        assertTrue(opened.startsWith("HTTP/1.1 101 "), opened);
    }

    /** The refusal names the setting the runtime reports as the switch of the scheme check. */
    @Test
    void theSchemeRefusalNamesTheSettingTheRuntimeReports() throws Exception {
        server = WebSocketTestServer.builder(endpoints(config(EchoEndpoint.class, "/ws")))
                .initParameter(SAME_SCHEME + ".setting-name", "app.ws.same-scheme").start();

        try (var warnings = new LogLines(LogLines.FOY_WEBSOCKET, Level.WARNING)) {
            String refused = RawHandshake.send(server.port(), "/ws", "Origin: https://127.0.0.1:" + server.port());

            assertTrue(refused.startsWith("HTTP/1.1 403 "), refused);
            assertTrue(warnings.messages().stream()
                    .anyMatch(m -> m.contains("app.ws.same-scheme=false") && !m.contains(SAME_SCHEME)),
                    warnings.messages()::toString);
        }
    }

    @Test
    void aSameSchemeParameterThatIsNotABooleanStopsTheDeployment() {
        var builder = WebSocketTestServer.builder(endpoints()).initParameter(SAME_SCHEME, "yes");

        var failure = assertThrows(ServletException.class, builder::start);

        assertTrue(messages(failure).contains(SAME_SCHEME), messages(failure));
    }

    @Test
    void noOriginIsAccepted() throws Exception {
        server = WebSocketTestServer.start(endpoints(config(EchoEndpoint.class, "/ws")));

        String head = RawHandshake.send(server.port(), "/ws");

        assertTrue(head.startsWith("HTTP/1.1 101 "), head);
    }

    /**
     * A {@code Host} that is not {@code host[:port]} would move the path of {@code Session.getRequestURI()}
     * away from the one matched and authorized: 400. Chappe refuses it before the handshake reaches Foy
     * (BUG-20261205-86), so nothing logs the query.
     */
    @Test
    void aHostThatIsNotAnAuthorityIs400() throws Exception {
        server = WebSocketTestServer.start(endpoints(config(EchoEndpoint.class, "/ws")));

        try (var debug = new LogLines(LogLines.FOY_WEBSOCKET, Level.FINE)) {
            String head = RawHandshake.sendWithHost(server.port(), "x/admin?", "/ws?v-pushId=secret");

            assertTrue(head.startsWith("HTTP/1.1 400 "), head);
            assertFalse(head.contains("secret"), head);
            assertTrue(debug.messages().stream().noneMatch(m -> m.contains("secret")), debug.messages()::toString);
        }
        assertEquals(0, INSTANCES.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"app.example.com:8443", "[::1]:8080", "[2001:db8::1]"})
    void aHostWithAPortOrAnIpv6LiteralIsAccepted(String host) throws Exception {
        server = WebSocketTestServer.start(endpoints(config(RecordingEndpoint.class, "/ws")));

        String head = RawHandshake.sendWithHost(server.port(), host, "/ws");

        assertTrue(head.startsWith("HTTP/1.1 101 "), head);
        assertEquals("/ws", nextSession().getRequestURI().getPath());
    }

    /** BUG-20261210-15: the session's URI carries the path matched and authorized, not the raw request target. */
    @Test
    void theSessionUriCarriesTheMatchedPathNotTheRawTarget() throws Exception {
        server = WebSocketTestServer.builder(endpoints(config(RecordingEndpoint.class, "/push/chat")))
                .contextPath("/ctx").start();

        String head = RawHandshake.send(server.port(), "/ctx/push/admin;x=1/../chat?id=1");

        assertTrue(head.startsWith("HTTP/1.1 101 "), head);
        URI uri = nextSession().getRequestURI();
        assertEquals("/ctx/push/chat", uri.getPath());
        assertEquals("id=1", uri.getQuery());
    }

    /** BUG-20261210-15: a raw {@code #} has no place in a request target; the path after it would be resolved. */
    @Test
    void aRawFragmentInTheRequestTargetIs400() throws Exception {
        server = WebSocketTestServer.builder(endpoints(config(RecordingEndpoint.class, "/push/chat")))
                .contextPath("/ctx").start();

        String head = RawHandshake.send(server.port(), "/ctx/push/admin#/../chat");

        assertTrue(head.startsWith("HTTP/1.1 400 "), head);
    }

    /** A request target {@code java.net.URI} refuses is 400, logged at DEBUG with the reason and without the query. */
    @Test
    void aRequestTargetThatIsNotAUriIs400() throws Exception {
        server = WebSocketTestServer.start(endpoints(config(EchoEndpoint.class, "/ws")));

        try (var debug = new LogLines(LogLines.FOY_WEBSOCKET, Level.FINE)) {
            String head = RawHandshake.send(server.port(), "/ws?v-pushId=se|cret");

            assertTrue(head.startsWith("HTTP/1.1 400 "), head);
            assertTrue(debug.messages().stream()
                            .anyMatch(m -> m.contains("\"/ws\"") && m.contains("Illegal character in query")),
                    debug.messages()::toString);
            assertTrue(debug.messages().stream().noneMatch(m -> m.contains("cret")), debug.messages()::toString);
        }
        assertEquals(0, INSTANCES.get());
    }

    @Test
    void theInitParameterOpensAListedOriginAndStar() throws Exception {
        server = WebSocketTestServer.builder(endpoints(config(EchoEndpoint.class, "/ws")))
                .initParameter(ALLOWED_ORIGINS, "https://admin.example.com, http://localhost:5173").start();

        assertNotNull(new Client().connect("/ws", "Origin", "https://admin.example.com"));
        assertEquals(403, refusedStatus(new Client().attempt("/ws", "Origin", "https://other.example.com")));

        server.close();
        server = WebSocketTestServer.builder(endpoints(config(EchoEndpoint.class, "/ws")))
                .initParameter(ALLOWED_ORIGINS, "*").start();

        assertNotNull(new Client().connect("/ws", "Origin", "https://other.example.com"));
    }

    @Test
    void aMalformedInitParameterStopsTheDeployment() {
        var builder = WebSocketTestServer.builder(endpoints()).initParameter(ALLOWED_ORIGINS, "ftp://files.example");

        var failure = assertThrows(ServletException.class, builder::start);

        assertTrue(messages(failure).contains(ALLOWED_ORIGINS), messages(failure));
    }

    @Test
    void theSessionCookieAndAModifyHandshakeHeaderReachThe101() throws Exception {
        server = WebSocketTestServer.start(onStart(ctx -> {
            ctx.addFilter("session", new SessionFilter()).addMappingForUrlPatterns(null, false, "/*");
            container(ctx).addEndpoint(ServerEndpointConfig.Builder.create(EchoEndpoint.class, "/ws")
                    .configurator(new HeaderConfigurator()).build());
        }));

        String head = RawHandshake.send(server.port(), "/ws");

        assertTrue(head.startsWith("HTTP/1.1 101 "), head);
        String lower = head.toLowerCase(Locale.ROOT);
        assertTrue(lower.contains("\r\nset-cookie: jsessionid="), head);
        assertTrue(lower.contains("\r\nx-handshake: modified\r\n"), head);
    }

    @Test
    void aSecurityConstraintRefusesTheHandshake() throws Exception {
        server = WebSocketTestServer.builder(endpoints(config(EchoEndpoint.class, "/secured/rooms/{room}")))
                .descriptor(SECURED).user("alice", "secret", "member").start();

        int status = refusedStatus(new Client().attempt("/secured/rooms/r1"));

        assertTrue(status == 401 || status == 403, "status " + status);
        assertEquals(0, INSTANCES.get());
    }

    @Test
    void aDuplicatePathThrowsDeploymentException() throws Exception {
        server = WebSocketTestServer.start(endpoints(config(EchoEndpoint.class, "/rooms/{room}")));
        ServerContainer container = container(server.context());
        var duplicate = config(EchoEndpoint.class, "/rooms/{name}");

        assertThrows(DeploymentException.class, () -> container.addEndpoint(duplicate));
    }

    @Test
    void aClassThatIsNoEndpointAndTheClientApiThrowDeploymentException() throws Exception {
        server = WebSocketTestServer.start(endpoints());
        ServerContainer container = container(server.context());
        var notAnEndpoint = config(NotAnEndpoint.class, "/annotated");
        var endpoint = new EchoEndpoint();
        var clientConfig = ClientEndpointConfig.Builder.create().build();
        URI uri = server.uri("ws", "/ws");

        assertTrue(assertThrows(DeploymentException.class, () -> container.addEndpoint(notAnEndpoint))
                .getMessage().contains(NotAnEndpoint.class.getName()));
        assertTrue(assertThrows(DeploymentException.class, () -> container.addEndpoint(EchoEndpoint.class))
                .getMessage().contains(EchoEndpoint.class.getName()));
        assertTrue(assertThrows(DeploymentException.class, () -> container.connectToServer(endpoint, uri))
                .getMessage().contains("lot 3"));
        assertTrue(assertThrows(DeploymentException.class, () -> container.connectToServer(EchoEndpoint.class, uri))
                .getMessage().contains("lot 3"));
        assertTrue(assertThrows(DeploymentException.class,
                () -> container.connectToServer(endpoint, clientConfig, uri)).getMessage().contains("lot 3"));
        assertTrue(assertThrows(DeploymentException.class,
                () -> container.connectToServer(EchoEndpoint.class, clientConfig, uri)).getMessage().contains("lot 3"));
        assertEquals(Set.of(), container.getInstalledExtensions());
    }

    @Test
    void addEndpointWorksAfterDeployment() throws Exception {
        server = WebSocketTestServer.start(endpoints());
        container(server.context()).addEndpoint(config(EchoEndpoint.class, "/late"));
        var client = new Client();

        WebSocket ws = client.connect("/late");
        ws.sendText("late", true).get(WAIT, SECONDS);

        assertEquals("late", client.next());
    }

    @Test
    void anApplicationConfiguratorDecidesTheOrigin() throws Exception {
        server = WebSocketTestServer.start(endpoints(ServerEndpointConfig.Builder.create(EchoEndpoint.class, "/ws")
                .configurator(new AnyOriginConfigurator()).build()));
        var client = new Client();

        WebSocket ws = client.connect("/ws", "Origin", "https://elsewhere.example");
        ws.sendText("open", true).get(WAIT, SECONDS);

        assertEquals("open", client.next());
    }

    @Test
    void theSessionReportsTheHandshakeData() throws Exception {
        var rooms = ServerEndpointConfig.Builder.create(RecordingEndpoint.class, "/secured/rooms/{room}")
                .subprotocols(List.of("chat")).build();
        server = WebSocketTestServer.builder(endpoints(rooms))
                .descriptor(SECURED).user("alice", "secret", "member").start();
        String basic = "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));

        WebSocket first = new Client().connect(HTTP.newWebSocketBuilder().header("Authorization", basic)
                .subprotocols("other", "chat"), "/secured/rooms/r1");
        Session one = nextSession();
        new Client().connect(HTTP.newWebSocketBuilder().header("Authorization", basic)
                .subprotocols("chat"), "/secured/rooms/r2");
        Session two = nextSession();

        assertEquals("chat", first.getSubprotocol());
        assertEquals(Map.of("room", "r1"), one.getPathParameters());
        assertEquals(Map.of("room", "r2"), two.getPathParameters());
        assertEquals("alice", one.getUserPrincipal().getName());
        assertEquals("13", one.getProtocolVersion());
        assertNotEquals(one.getId(), two.getId());
        assertEquals("chat", one.getNegotiatedSubprotocol());
        assertEquals(List.of(), one.getNegotiatedExtensions());
        assertTrue(one.isOpen());
        assertEquals(Set.of(one, two), one.getOpenSessions());
    }

    @Test
    void anAuthenticatedWebSocketClosesWith1008WhenItsHttpSessionIsInvalidated() throws Exception {
        server = formServer();
        String cookie = cookie(get("/signin"));
        var client = new Client();
        client.connect("/secured/rooms/r1", "Cookie", cookie);
        Session session = nextSession();
        assertEquals("alice", session.getUserPrincipal().getName());

        assertEquals("invalidated", get("/logout", "Cookie", cookie).body());

        assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY.getCode(), client.closeCode());
        CloseReason heard = CLOSES.poll(WAIT, SECONDS);
        assertNotNull(heard, "onClose did not run");
        assertEquals(CloseReason.CloseCodes.CLOSED_ABNORMALLY, heard.getCloseCode(), "a close of the container");
        assertEquals("the HTTP session ended", heard.getReasonPhrase());
        assertFalse(session.isOpen());
        assertEquals(null, session.getUserPrincipal(), "the principal ended with the HTTP session");
    }

    @Test
    void anAuthenticatedWebSocketClosesWith1008WhenItsHttpSessionTimesOut() throws Exception {
        server = formServer();
        String cookie = cookie(get("/signin?short"));
        var client = new Client();
        client.connect("/secured/rooms/r1", "Cookie", cookie);
        Session session = nextSession();

        // Expiry is lazy: a request past the one-second interval expires the session, one that comes earlier only
        // touches it. Each round waits for the Close itself, longer than the interval, then sends that request.
        Integer code = null;
        String state = "live";
        for (int attempt = 0; attempt < 5 && code == null; attempt++) {
            try {
                code = client.closeCode.get(1_200, MILLISECONDS);
            } catch (TimeoutException _) {
                state = get("/check", "Cookie", cookie).body();
            }
        }
        assertEquals("none", state, "the HTTP session expired");

        assertEquals(Integer.valueOf(CloseReason.CloseCodes.VIOLATED_POLICY.getCode()), code);
        assertEquals(null, session.getUserPrincipal(), "the principal ended with the HTTP session");
    }

    @Test
    void anAuthenticatedWebSocketFollowsItsHttpSessionAcrossAnIdChange() throws Exception {
        server = formServer();
        String cookie = cookie(get("/signin"));
        var client = new Client();
        client.connect("/secured/rooms/r1", "Cookie", cookie);
        Session session = nextSession();

        String renamed = cookie(get("/rotate", "Cookie", cookie));
        assertNotEquals(cookie, renamed);
        assertTrue(session.isOpen(), "an id change does not end the HTTP session");
        assertEquals("invalidated", get("/logout", "Cookie", renamed).body());

        assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY.getCode(), client.closeCode());
        assertEquals(null, session.getUserPrincipal());
    }

    @Test
    void anAuthenticatedWebSocketWhoseHttpSessionEndedBeforeItOpenedClosesAtOnce() throws Exception {
        server = formServer();
        String cookie = cookie(get("/signin"));
        var client = new Client();

        client.connect("/secured/doomed", "Cookie", cookie);

        assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY.getCode(), client.closeCode());
        CloseReason heard = CLOSES.poll(WAIT, SECONDS);
        assertNotNull(heard, "onClose did not run");
        assertEquals("the HTTP session ended", heard.getReasonPhrase());
    }

    @Test
    void anAuthenticatedWebSocketClosesWith1008WhenItsHttpSessionLogsOut() throws Exception {
        server = formServer();
        String cookie = cookie(get("/signin"));
        var client = new Client();
        client.connect("/secured/rooms/r1", "Cookie", cookie);
        Session session = nextSession();

        assertEquals("out", get("/signout", "Cookie", cookie).body());

        assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY.getCode(), client.closeCode());
        CloseReason heard = CLOSES.poll(WAIT, SECONDS);
        assertNotNull(heard, "onClose did not run");
        assertEquals(CloseReason.CloseCodes.CLOSED_ABNORMALLY, heard.getCloseCode(), "a close of the container");
        assertEquals("the user logged out", heard.getReasonPhrase());
        assertEquals(null, session.getUserPrincipal(), "the principal ended with the logout");
        assertEquals("live", get("/check", "Cookie", cookie).body(), "the logout kept the HTTP session");
    }

    @Test
    void aLogoutClosesOnlyTheWebSocketsOfItsHttpSession() throws Exception {
        server = formServer();
        String leaving = cookie(get("/signin"));
        String staying = cookie(get("/signin"));
        var left = new Client();
        var stays = new Client();
        left.connect("/secured/rooms/r1", "Cookie", leaving);
        nextSession();
        WebSocket ws = stays.connect("/secured/rooms/r1", "Cookie", staying);
        Session other = nextSession();

        get("/signout", "Cookie", leaving);
        assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY.getCode(), left.closeCode());
        ws.sendText("still open", true).get(WAIT, SECONDS);

        assertEquals("still open", stays.next(), "the same user, logged in through another HTTP session");
        assertEquals("alice", other.getUserPrincipal().getName());
    }

    @Test
    void aLogoutThenAnInvalidationClosesTheWebSocketOnce() throws Exception {
        server = formServer();
        String cookie = cookie(get("/signin"));
        var client = new Client();
        client.connect("/secured/rooms/r1", "Cookie", cookie);
        nextSession();

        assertEquals("out", get("/signout?invalidate", "Cookie", cookie).body());

        assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY.getCode(), client.closeCode());
        CloseReason heard = CLOSES.poll(WAIT, SECONDS);
        assertNotNull(heard, "onClose did not run");
        assertEquals("the user logged out", heard.getReasonPhrase());
        assertEquals(null, CLOSES.poll(500, MILLISECONDS), "onClose ran once");
    }

    @Test
    void aLoginAsAnotherUserOnTheSameHttpSessionClosesTheWebSocketsOfThePreviousOne() throws Exception {
        server = formServer();
        String cookie = cookie(get("/signin"));
        var alice = new Client();
        alice.connect("/secured/rooms/r1", "Cookie", cookie);
        Session aliceSession = nextSession();

        String bobCookie = formLogin(cookie, "bob");

        assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY.getCode(), alice.closeCode());
        assertEquals(null, aliceSession.getUserPrincipal(), "alice's login ended with bob's");
        var bob = new Client();
        WebSocket ws = bob.connect("/secured/rooms/r1", "Cookie", bobCookie);
        Session bobSession = nextSession();
        ws.sendText("bob here", true).get(WAIT, SECONDS);
        assertEquals("bob here", bob.next());
        assertEquals("bob", bobSession.getUserPrincipal().getName());
    }

    @Test
    void aLoginAgainAsTheSameUserKeepsTheWebSocketOpen() throws Exception {
        server = formServer();
        String cookie = cookie(get("/signin"));
        var client = new Client();
        WebSocket ws = client.connect("/secured/rooms/r1", "Cookie", cookie);
        Session session = nextSession();

        formLogin(cookie, "alice");
        ws.sendText("still open", true).get(WAIT, SECONDS);

        assertEquals("still open", client.next());
        assertEquals("alice", session.getUserPrincipal().getName());
    }

    @Test
    void aFailingSessionListenerOfTheApplicationDoesNotKeepTheWebSocketOpen() throws Exception {
        // Registered after the WebSocket container's own: destroy listeners run in reverse order, so it runs first.
        server = formServer(ctx -> ctx.addListener(new FailingSessionListener()));
        String cookie = cookie(get("/signin"));
        var client = new Client();
        client.connect("/secured/rooms/r1", "Cookie", cookie);
        Session session = nextSession();

        assertEquals("invalidated", get("/logout", "Cookie", cookie).body());

        assertEquals(CloseReason.CloseCodes.VIOLATED_POLICY.getCode(), client.closeCode());
        assertEquals(null, session.getUserPrincipal());
    }

    @Test
    void aBasicWebSocketStaysOpenWhenAnHttpSessionOfTheApplicationEnds() throws Exception {
        server = WebSocketTestServer.builder(onStart(ctx -> {
            ctx.addServlet("login", new LoginServlet()).addMapping("/secured/login");
            ctx.addServlet("logout", new InvalidatingServlet()).addMapping("/logout");
            container(ctx).addEndpoint(config(WatchedEndpoint.class, "/secured/rooms/{room}"));
        })).descriptor(SECURED).user("alice", "secret", "member").start();
        String cookie = cookie(get("/secured/login", "Authorization", BASIC_ALICE));
        var client = new Client();
        WebSocket ws = client.connect("/secured/rooms/r1", "Authorization", BASIC_ALICE, "Cookie", cookie);
        Session session = nextSession();

        assertEquals("invalidated", get("/logout", "Cookie", cookie).body());
        ws.sendText("still open", true).get(WAIT, SECONDS);

        assertEquals("still open", client.next(), "BASIC authenticates every request: the session held no login");
        assertEquals("alice", session.getUserPrincipal().getName());
    }

    @Test
    void anAnonymousWebSocketStaysOpenWhenItsHttpSessionIsInvalidated() throws Exception {
        server = WebSocketTestServer.start(onStart(ctx -> {
            ctx.addServlet("login", new LoginServlet()).addMapping("/login");
            ctx.addServlet("logout", new InvalidatingServlet()).addMapping("/logout");
            container(ctx).addEndpoint(config(EchoEndpoint.class, "/ws"));
        }));
        HttpResponse<String> login = login();
        var client = new Client();
        WebSocket ws = client.connect("/ws", "Cookie", cookie(login));

        assertEquals("invalidated", get("/logout", "Cookie", cookie(login)).body());
        ws.sendText("still open", true).get(WAIT, SECONDS);

        assertEquals("still open", client.next());
    }

    @Test
    void upgradeHttpToWebSocketFromAServlet() throws Exception {
        server = WebSocketTestServer.start(onStart(ctx ->
                ctx.addServlet("upgrade", new UpgradingServlet()).addMapping("/upgrade")));
        var client = new Client();

        WebSocket ws = client.connect("/upgrade");
        ws.sendText("upgraded", true).get(WAIT, SECONDS);

        assertEquals("upgraded", client.next());
        assertEquals(Map.of("room", "servlet"), nextSession().getPathParameters());
    }

    // ---------------------------------------------------------------- helpers

    /** What a test does when the application starts. */
    @FunctionalInterface
    interface Setup {
        void run(ServletContext context) throws DeploymentException;
    }

    private static ServletContextListener onStart(Setup setup) {
        return new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent event) {
                try {
                    setup.run(event.getServletContext());
                } catch (DeploymentException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    private static ServletContextListener endpoints(ServerEndpointConfig... configs) {
        return onStart(ctx -> {
            for (ServerEndpointConfig config : configs) {
                container(ctx).addEndpoint(config);
            }
        });
    }

    /** {@code /session}: a {@link UserPropertiesEndpoint} whose configurator stores the HTTP session id. */
    private static ServerEndpointConfig httpSessionConfig() {
        return ServerEndpointConfig.Builder.create(UserPropertiesEndpoint.class, "/session")
                .configurator(new HttpSessionConfigurator()).build();
    }

    /** A login servlet on {@code /login}, which creates the HTTP session, and the endpoint {@code config}. */
    private static ServletContextListener sessionAwareEndpoint(ServerEndpointConfig config) {
        return onStart(ctx -> {
            ctx.addServlet("login", new LoginServlet()).addMapping("/login");
            container(ctx).addEndpoint(config);
        });
    }

    /**
     * An application under {@link #SECURED_FORM} with alice: {@link WatchedEndpoint} on {@code /secured/rooms/{room}},
     * and on {@code /secured/doomed} with {@link InvalidatingConfigurator}; the unsecured {@code /signin}
     * ({@link SignInServlet}), {@code /logout} ({@link InvalidatingServlet}), {@code /check}
     * ({@link SessionCheckServlet}), {@code /rotate} ({@link RotatingServlet}) and {@code /signout}
     * ({@link SignOutServlet}).
     */
    private static WebSocketTestServer formServer() throws ServletException {
        return formServer(ctx -> { });
    }

    /** {@link #formServer()}, with what {@code extra} adds once the WebSocket container is set up. */
    private static WebSocketTestServer formServer(Setup extra) throws ServletException {
        return WebSocketTestServer.builder(onStart(ctx -> {
            extra.run(ctx);
            ctx.addServlet("signin", new SignInServlet()).addMapping("/signin");
            ctx.addServlet("signout", new SignOutServlet()).addMapping("/signout");
            ctx.addServlet("logout", new InvalidatingServlet()).addMapping("/logout");
            ctx.addServlet("check", new SessionCheckServlet()).addMapping("/check");
            ctx.addServlet("rotate", new RotatingServlet()).addMapping("/rotate");
            container(ctx).addEndpoint(config(WatchedEndpoint.class, "/secured/rooms/{room}"));
            container(ctx).addEndpoint(ServerEndpointConfig.Builder.create(WatchedEndpoint.class, "/secured/doomed")
                    .configurator(new InvalidatingConfigurator()).build());
        })).descriptor(SECURED_FORM).user("alice", "secret", "member").user("bob", "secret", "member").start();
    }

    /**
     * A FORM login of {@code user} through {@code /j_security_check}, on the HTTP session of {@code cookie}; the
     * session cookie the container sets then, with its new id.
     */
    private String formLogin(String cookie, String user) throws IOException, InterruptedException {
        HttpRequest login = HttpRequest.newBuilder(server.uri("http", "/j_security_check"))
                .header("Cookie", cookie)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("j_username=" + user + "&j_password=secret"))
                .build();
        HttpResponse<String> response = HTTP.send(login, HttpResponse.BodyHandlers.ofString());
        assertEquals(302, response.statusCode(), response.body());
        return response.headers().firstValue("Set-Cookie").map(c -> c.split(";", 2)[0]).orElse(cookie);
    }

    /** A {@code GET} of {@code path} with the given header name and value pairs. */
    private HttpResponse<String> get(String path, String... headerPairs) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(server.uri("http", path));
        for (int i = 0; i < headerPairs.length; i += 2) {
            request.header(headerPairs[i], headerPairs[i + 1]);
        }
        HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), path + ": " + response.body());
        return response;
    }

    /** A new HTTP session: its id is the body. */
    private HttpResponse<String> login() throws IOException, InterruptedException {
        return HTTP.send(HttpRequest.newBuilder(server.uri("http", "/login")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** The {@code name=value} of the session cookie {@code login} set. */
    private static String cookie(HttpResponse<String> login) {
        return login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
    }

    private static ServerEndpointConfig config(Class<?> endpointClass, String path) {
        return ServerEndpointConfig.Builder.create(endpointClass, path).build();
    }

    private static ServerContainer container(ServletContext context) {
        return (ServerContainer) context.getAttribute(ServerContainer.class.getName());
    }

    private static void send(Session session, String text) {
        try {
            session.getBasicRemote().sendText(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Session nextSession() throws InterruptedException {
        Session session = SESSIONS.poll(WAIT, SECONDS);
        assertNotNull(session, "no session opened within " + WAIT + " s");
        return session;
    }

    /** The status of a handshake the JDK client saw refused. */
    private static int refusedStatus(CompletableFuture<WebSocket> attempt) {
        var failure = assertThrows(ExecutionException.class, () -> attempt.get(WAIT, SECONDS));
        return assertInstanceOf(WebSocketHandshakeException.class, failure.getCause()).getResponse().statusCode();
    }

    /** Every message of the cause chain, for a check that must not depend on the wrapping. */
    private static String messages(Throwable failure) {
        var all = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            all.append(t).append('\n');
        }
        return all.toString();
    }

    /** A JDK client connection that queues the text messages it receives. */
    private final class Client implements WebSocket.Listener {
        private final BlockingQueue<String> texts = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();
        private final CompletableFuture<Integer> closeCode = new CompletableFuture<>();

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closeCode.complete(statusCode);
            return null;
        }

        /** The code of the Close frame the server sent, waited for. */
        int closeCode() throws Exception {
            return closeCode.get(WAIT, SECONDS);
        }

        /** Starts a handshake with the given header name and value pairs. */
        CompletableFuture<WebSocket> attempt(String path, String... headerPairs) {
            WebSocket.Builder builder = HTTP.newWebSocketBuilder();
            for (int i = 0; i < headerPairs.length; i += 2) {
                builder.header(headerPairs[i], headerPairs[i + 1]);
            }
            return builder.buildAsync(server.uri("ws", path), this);
        }

        WebSocket connect(String path, String... headerPairs) throws Exception {
            return attempt(path, headerPairs).get(WAIT, SECONDS);
        }

        WebSocket connect(WebSocket.Builder builder, String path) throws Exception {
            return builder.buildAsync(server.uri("ws", path), this).get(WAIT, SECONDS);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                texts.add(partial.toString());
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        String next() throws InterruptedException {
            String text = texts.poll(WAIT, SECONDS);
            assertNotNull(text, "no message within " + WAIT + " s");
            return text;
        }
    }
}
