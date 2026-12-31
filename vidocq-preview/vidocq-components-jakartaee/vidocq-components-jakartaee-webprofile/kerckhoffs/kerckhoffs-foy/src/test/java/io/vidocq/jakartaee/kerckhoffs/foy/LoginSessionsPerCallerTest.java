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
package io.vidocq.jakartaee.kerckhoffs.foy;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.chappe.FoyChappeBoot;
import io.vidocq.jakartaee.kerckhoffs.core.internal.mechanism.AutoApplySessionSupport;
import io.vidocq.jakartaee.kerckhoffs.core.internal.mechanism.FormAuthenticationMechanism;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanism;
import jakarta.security.enterprise.credential.UsernamePasswordCredential;
import jakarta.security.enterprise.identitystore.CredentialValidationResult;
import jakarta.security.enterprise.identitystore.IdentityStoreHandler;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261214-16: one account that logs in through the FORM mechanism, or under {@code @AutoApplySession}, again and
 * again without sending the session
 * cookie back keeps at most {@code maxSessionsPerPrincipal} sessions (10 by default): it no longer fills Foy's live
 * session limit, and another account can still log in.
 */
class LoginSessionsPerCallerTest {

    /** The hook in service, so that {@link Who} can ask it which caller the session holds. */
    private static volatile MechanismRequestAuthentication inService;

    /** Answers who the request runs as, and which caller its session holds the login of. */
    public static class Who extends HttpServlet {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            var session = req.getSession(false);
            resp.getWriter().write("user=" + req.getRemoteUser()
                    + (session == null ? "" : " session=" + inService.loginCaller(session)));
        }
    }

    /**
     * A mechanism that authenticates each request from its own credential (the {@code X-Caller} header) under
     * {@code @AutoApplySession}: each request without the session cookie keeps its caller in a new session.
     */
    private static final HttpAuthenticationMechanism AUTO_APPLY = (req, res, context) ->
            AutoApplySessionSupport.validateRequest(req, context, () -> req.getHeader("X-Caller") == null
                    ? context.doNothing()
                    : context.notifyContainerAboutLogin(req.getHeader("X-Caller"), Set.of()));

    private static final IdentityStoreHandler USERS = credential ->
            credential instanceof UsernamePasswordCredential given
                    && (given.compareTo("alice", "a-secret") || given.compareTo("bob", "b-secret"))
                    ? new CredentialValidationResult(given.getCaller())
                    : CredentialValidationResult.INVALID_RESULT;

    private static FoyChappeBoot.Builder app() {
        return app(new FormAuthenticationMechanism("/login", "", false, () -> USERS));
    }

    private static FoyChappeBoot.Builder app(HttpAuthenticationMechanism mechanism) {
        String xml = """
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
              <servlet><servlet-name>who</servlet-name><servlet-class>%s</servlet-class></servlet>
              <servlet-mapping><servlet-name>who</servlet-name><url-pattern>/who</url-pattern></servlet-mapping>
            </web-app>""".formatted(Who.class.getName());
        inService = new MechanismRequestAuthentication(() -> mechanism);
        return FoyChappeBoot.builder().classLoader(LoginSessionsPerCallerTest.class.getClassLoader())
                .discoverPluggability(false).contextPath("/")
                .webXml(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))
                .requestAuthentication(inService);
    }

    private static HttpResponse<String> login(HttpClient client, int port, String user, String password,
                                              String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/j_security_check"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("j_username=" + user + "&j_password=" + password));
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * BUG-20261219-52: the Jakarta Security FORM mechanism answers {@code j_security_check} too; a login posted from
     * another site is refused before it reaches the mechanism, and creates no session.
     */
    @Test
    void aLoginPostedFromAnotherSiteIsRefusedBeforeTheMechanism() throws Exception {
        try (var mounted = app().build().orElseThrow();
             var client = HttpClient.newHttpClient();
             Server server = Server.builder().host("localhost").port(0).handler(mounted.handler()).build()) {
            server.start();
            int port = server.port();

            var crossSite = login(client, port, "alice", "a-secret", "Sec-Fetch-Site", "cross-site");
            assertEquals(403, crossSite.statusCode());
            assertTrue(crossSite.headers().firstValue("set-cookie").isEmpty(), "no session");
            assertEquals(403, login(client, port, "alice", "a-secret", "Origin", "https://evil.example").statusCode());
            assertEquals(0, mounted.activeSessions());

            assertEquals(302, login(client, port, "alice", "a-secret", "Sec-Fetch-Site", "same-origin",
                    "Origin", "http://localhost:" + port).statusCode());
            assertEquals(302, login(client, port, "alice", "a-secret").statusCode(), "neither header");
        }
    }

    @Test
    void oneAccountLoggingInWithoutTheCookieNoLongerFillsTheSessionLimit() throws Exception {
        try (var mounted = app().maxActiveSessions(50).build().orElseThrow();
             var client = HttpClient.newHttpClient();
             Server server = Server.builder().host("localhost").port(0).handler(mounted.handler()).build()) {
            server.start();

            for (int i = 0; i < 1_000; i++) {
                assertEquals(302, login(client, server.port(), "alice", "a-secret").statusCode(), "login " + i);
            }
            assertEquals(10, mounted.activeSessions(), "alice holds the default cap of sessions, no more");

            HttpResponse<String> bob = login(client, server.port(), "bob", "b-secret");
            assertEquals(302, bob.statusCode(), "another account still logs in");
            String header = bob.headers().firstValue("set-cookie").orElseThrow();
            var who = HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/who"))
                    .header("Cookie", header.substring(0, header.indexOf(';'))).GET().build();
            assertEquals("user=bob session=bob", client.send(who, HttpResponse.BodyHandlers.ofString()).body());
        }
    }

    private static HttpResponse<String> as(HttpClient client, int port, String caller) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/who"))
                .header("X-Caller", caller).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void oneAccountAuthenticatingEachRequestUnderAutoApplySessionNoLongerFillsTheSessionLimit() throws Exception {
        try (var mounted = app(AUTO_APPLY).maxActiveSessions(50).maxSessionsPerPrincipal(5).build().orElseThrow();
             var client = HttpClient.newHttpClient();
             Server server = Server.builder().host("localhost").port(0).handler(mounted.handler()).build()) {
            server.start();

            for (int i = 0; i < 1_000; i++) {
                assertEquals("user=alice session=alice", as(client, server.port(), "alice").body(), "request " + i);
            }
            assertEquals(5, mounted.activeSessions(), "alice holds the configured cap of sessions, no more");
            assertEquals("user=bob session=bob", as(client, server.port(), "bob").body());
        }
    }
}
