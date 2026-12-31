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

import io.vidocq.jakartaee.foy.internal.boot.DeployOptions;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import io.vidocq.jakartaee.foy.internal.http.RequestLimits;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.LoginConfigDef;
import io.vidocq.jakartaee.foy.spi.security.Identity;
import io.vidocq.jakartaee.foy.spi.security.RequestAuthentication;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.vidocq.jakartaee.foy.internal.security.SecureApp.constraint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hook a Jakarta Authentication runtime installs around every request (Jakarta Security 4.0, section 2.5):
 * it is asked for each request, mandatory or not, and what it answers decides the request. The refusals come first.
 */
class RequestAuthenticationEndToEndTest {

    public static class Who extends HttpServlet {
        @Override protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write("user=" + req.getRemoteUser() + " type=" + req.getAuthType()
                    + " admin=" + req.isUserInRole("admin"));
        }
    }

    public static class Ops extends HttpServlet {
        @Override protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            try {
                switch (req.getServletPath()) {
                    case "/out" -> req.logout();
                    case "/in" -> req.login("alice", "a-secret");
                    default -> resp.getWriter().write("authenticate=" + req.authenticate(resp));
                }
            } catch (jakarta.servlet.ServletException e) {
                resp.sendError(409, e.getMessage());
            }
        }
    }

    /** Answers {@code outcome} and remembers whether each request was mandatory. */
    private static final class Scripted implements RequestAuthentication {
        final List<Boolean> mandatory = new ArrayList<>();
        final List<String> cleaned = new ArrayList<>();
        private final Outcome outcome;

        Scripted(Outcome outcome) { this.outcome = outcome; }

        @Override public Outcome validateRequest(HttpServletRequest request, HttpServletResponse response,
                                                 boolean mandatory) throws IOException {
            this.mandatory.add(mandatory);
            if (outcome instanceof Outcome.ResponseSent) response.sendError(418);
            return outcome;
        }

        @Override public void cleanSubject(HttpServletRequest request) { cleaned.add(request.getRequestURI()); }
    }

    private static WebAppModel model() {
        return WebAppModel.builder("/")
                .servlet(new ServletDecl("who", Who.class, Who::new, List.of("/open", "/admin/*"), Map.of(), -1, false))
                .servlet(new ServletDecl("ops", Ops.class, Ops::new, List.of("/out", "/in", "/ask"), Map.of(), -1, false))
                .securityConstraints(List.of(constraint(List.of("/admin/*"), List.of(), List.of(), List.of("admin"), null)))
                .loginConfig(new LoginConfigDef("BASIC", "Corp", null, null))
                .build();
    }

    private static SecuritySettings with(RequestAuthentication hook) {
        return SecuritySettings.DEFAULTS.withIdentityStore(SecureApp.USERS).withRequestAuthentication(hook);
    }

    @Test
    void aProtectedResourceThatNobodyIdentifiedIsRefusedNotChallenged() throws Exception {
        var hook = new Scripted(RequestAuthentication.anonymous());
        try (var app = new SecureApp(model(), with(hook))) {
            var response = app.get("/admin/x");

            assertEquals(403, response.statusCode());
            assertTrue(response.headers().firstValue("WWW-Authenticate").isEmpty());
            assertEquals(List.of(true), hook.mandatory);
        }
    }

    @Test
    void aResponseTheHookProducedStopsTheRequest() throws Exception {
        try (var app = new SecureApp(model(), with(new Scripted(RequestAuthentication.responseSent())))) {
            assertEquals(418, app.get("/admin/x").statusCode());
            assertEquals(418, app.get("/open").statusCode(), "an unprotected resource is asked too");
        }
    }

    @Test
    void anIdentityWithoutTheRoleIsForbidden() throws Exception {
        var hook = new Scripted(RequestAuthentication.authenticated(Identity.of("bob", Set.of("user")), "HTTP"));
        try (var app = new SecureApp(model(), with(hook))) {
            assertEquals(403, app.get("/admin/x").statusCode());
        }
    }

    @Test
    void aHookThatThrowsFailsClosed() throws Exception {
        RequestAuthentication broken = (request, response, mandatory) -> {
            throw new IllegalStateException("boom");
        };
        try (var app = new SecureApp(model(), with(broken))) {
            assertEquals(500, app.get("/open").statusCode());
            assertEquals(500, app.get("/admin/x").statusCode());
        }
    }

    @Test
    void theIdentityTheHookEstablishedReachesTheServlet() throws Exception {
        var hook = new Scripted(RequestAuthentication.authenticated(Identity.of("alice", Set.of("admin")), "HTTP"));
        try (var app = new SecureApp(model(), with(hook))) {
            var response = app.get("/admin/x");

            assertEquals(200, response.statusCode());
            assertEquals("user=alice type=HTTP admin=true", response.body());
            assertEquals("user=alice type=HTTP admin=true", app.get("/open").body());
            assertEquals(List.of(true, false), hook.mandatory);
        }
    }

    @Test
    void aLoginByPasswordIsRefusedWhileTheRuntimeOwnsAuthentication() throws Exception {
        try (var app = new SecureApp(model(), with(new Scripted(RequestAuthentication.anonymous())))) {
            assertEquals(409, app.get("/in").statusCode());
        }
    }

    @Test
    void authenticateAsksTheHookAndReportsAnonymousAsNotAuthenticated() throws Exception {
        var hook = new Scripted(RequestAuthentication.anonymous());
        try (var app = new SecureApp(model(), with(hook))) {
            assertEquals("authenticate=false", app.get("/ask").body());
            assertEquals(List.of(false, true), hook.mandatory, "the request, then authenticate() itself");
        }
    }

    @Test
    void aLogoutLetsTheHookForgetTheCaller() throws Exception {
        var hook = new Scripted(RequestAuthentication.authenticated(Identity.of("alice", Set.of("admin")), "HTTP"));
        try (var app = new SecureApp(model(), with(hook))) {
            app.get("/out");

            assertEquals(List.of("/out"), hook.cleaned);
        }
    }

    /**
     * Remembers its caller in the session, as the FORM mechanism of Jakarta Security: the login request only
     * redirects, and an anonymous caller of a protected resource gets a session that saves the page it asked for.
     */
    private static class Remembering implements RequestAuthentication {
        @Override public Outcome validateRequest(HttpServletRequest request, HttpServletResponse response,
                                                 boolean mandatory) throws IOException {
            if ("login".equals(request.getQueryString())) {
                request.getSession().setAttribute("caller", "alice");
                response.sendRedirect("/open");
                return RequestAuthentication.responseSent();
            }
            HttpSession session = request.getSession(false);
            if (session != null && session.getAttribute("caller") != null) {
                return RequestAuthentication.authenticated(Identity.of("alice", Set.of("admin")), "FORM");
            }
            if (mandatory) request.getSession().setAttribute("requested", request.getRequestURI());
            return RequestAuthentication.anonymous();
        }

        @Override public void cleanSubject(HttpServletRequest request) {
            HttpSession session = request.getSession(false);
            if (session != null) session.removeAttribute("caller");
        }
    }

    /** {@link Remembering}, which also tells Foy which sessions hold its login. */
    private static class TellingLogins extends Remembering {
        @Override public boolean holdsLogin(HttpSession session) {
            return session.getAttribute("caller") != null;
        }
    }

    private static SecureApp withSessionLimit(RequestAuthentication hook, int maxActiveSessions) {
        return new SecureApp(model(), DeployOptions.defaults(SecureApp.class.getClassLoader())
                .withSecurity(with(hook))
                .withRequestLimits(RequestLimits.DEFAULTS.withMaxActiveSessions(maxActiveSessions)));
    }

    /**
     * BUG-20261206-110: a session the runtime says holds its login is kept at the live session limit from the login
     * on, before its client sent the id back: the redirect that follows the login finds it.
     */
    @Test
    void aLoginTheRuntimeRemembersInTheSessionIsKeptBeforeTheRedirectIsFollowed() throws Exception {
        try (var app = withSessionLimit(new TellingLogins(), 1)) {
            assertEquals(302, app.get("/open?login").statusCode());

            assertEquals(503, app.getWithoutCookies("/admin/x").statusCode(), "no session can make room");
            assertEquals("user=alice type=FORM admin=true", app.get("/open").body());
        }
    }

    /** A runtime that tells nothing: the session of a request that ended authenticated is kept all the same. */
    @Test
    void aSessionWhoseRequestEndedAuthenticatedIsKeptUntilTheLogout() throws Exception {
        try (var app = withSessionLimit(new Remembering(), 1)) {
            assertEquals(302, app.get("/open?login").statusCode());
            assertEquals("user=alice type=FORM admin=true", app.get("/open").body());

            assertEquals(503, app.getWithoutCookies("/admin/x").statusCode());

            assertEquals(200, app.get("/out").statusCode());
            assertEquals(403, app.getWithoutCookies("/admin/x").statusCode(),
                    "logged out, the session makes room: the new caller is anonymous, not refused");
            assertEquals(1, app.deployment.sessionManager().store().size());
        }
    }

    /** {@link Remembering}, whose logout fails, as a remember-me store that cannot be reached. */
    private static final class FailingToClean extends Remembering {
        @Override public void cleanSubject(HttpServletRequest request) {
            throw new IllegalStateException("store unreachable");
        }
    }

    /**
     * A logout whose {@code cleanSubject} throws still ends the login the session holds and tells the container's
     * session watches (the WebSocket container), then fails the request as before.
     */
    @Test
    void aLogoutWhoseCleanupFailsStillTellsTheSessionWatches() throws Exception {
        List<HttpSession> loggedOut = new ArrayList<>();
        try (var app = new SecureApp(model(), with(new FailingToClean()))) {
            app.deployment.sessionManager().listenerRegistry().register(new io.vidocq.jakartaee.foy.spi.session.SessionWatch() {
                @Override public void sessionIdChanged(jakarta.servlet.http.HttpSessionEvent event, String oldId) {
                    // not needed by this test
                }
                @Override public void loggedOut(HttpSession session) { loggedOut.add(session); }
            });
            assertEquals(302, app.get("/open?login").statusCode());

            assertEquals(500, app.get("/out").statusCode(), "the failure of the cleanup still fails the request");

            assertEquals(1, loggedOut.size());
        }
    }

    /** {@link TellingLogins}, which also names the caller whose login a session holds. */
    private static final class NamingLogins extends TellingLogins {
        @Override public String loginCaller(HttpSession session) {
            return (String) session.getAttribute("caller");
        }
    }

    /** {@link TellingLogins}, whose naming of the caller fails. */
    private static final class FailingToName extends TellingLogins {
        @Override public String loginCaller(HttpSession session) {
            throw new IllegalStateException("cannot tell");
        }
    }

    private static SecureApp withSessionsPerPrincipal(RequestAuthentication hook, int maxActive, int perPrincipal) {
        return new SecureApp(model(), DeployOptions.defaults(SecureApp.class.getClassLoader())
                .withSecurity(with(hook))
                .withRequestLimits(RequestLimits.DEFAULTS.withMaxActiveSessions(maxActive)
                        .withMaxSessionsPerPrincipal(perPrincipal)));
    }

    /**
     * BUG-20261214-16: the login requests of one caller that never send the cookie back keep at most
     * {@code maxSessionsPerPrincipal} sessions, counted from the caller the runtime names: the live session limit
     * keeps room for others.
     */
    @Test
    void theLoginsOfOneCallerTheRuntimeNamesAreBounded() throws Exception {
        try (var app = withSessionsPerPrincipal(new NamingLogins(), 5, 2)) {
            for (int i = 0; i < 20; i++) assertEquals(302, app.getWithoutCookies("/open?login").statusCode());

            assertEquals(2, app.deployment.sessionManager().store().size());
            assertEquals(302, app.get("/open?login").statusCode());
            assertEquals("user=alice type=FORM admin=true", app.get("/open").body());
        }
    }

    /** The requests that end authenticated count their session for the request's caller. */
    @Test
    void theAuthenticatedRequestsOfOneCallerAreBounded() throws Exception {
        try (var app = withSessionsPerPrincipal(new Remembering(), 5, 2)) {
            var client = app.newClient();
            for (int i = 0; i < 20; i++) {
                var login = app.request("/open?login").GET().build();
                assertEquals(302, client.send(login, java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode());
                var open = app.request("/open").GET().build();
                assertEquals("user=alice type=FORM admin=true",
                        client.send(open, java.net.http.HttpResponse.BodyHandlers.ofString()).body());
                client = app.newClient();
            }

            assertEquals(2, app.deployment.sessionManager().store().size());
        }
    }

    /** A runtime that fails to name the caller leaves the login counted for none: it is kept, as before. */
    @Test
    void aLoginWhoseCallerTheRuntimeFailsToNameIsNotCounted() throws Exception {
        try (var app = withSessionsPerPrincipal(new FailingToName(), 5, 1)) {
            for (int i = 0; i < 3; i++) assertEquals(302, app.getWithoutCookies("/open?login").statusCode());

            assertEquals(3, app.deployment.sessionManager().store().size());
        }
    }

    /**
     * At the end of a login request, while its session is still in use and not marked yet, asks for a new session, as
     * another client's request would at that moment, and records what it got.
     */
    public static class CreatesAtTheEndOfTheLogin implements jakarta.servlet.ServletRequestListener {
        static volatile io.vidocq.jakartaee.foy.internal.session.SessionManager manager;
        static final List<String> outcomes = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override public void requestDestroyed(jakarta.servlet.ServletRequestEvent event) {
            if (!"login".equals(((HttpServletRequest) event.getServletRequest()).getQueryString())) return;
            try {
                manager.createNew();
                outcomes.add("created");
            } catch (IllegalStateException e) {
                outcomes.add(e.getClass().getSimpleName());
            }
        }
    }

    /**
     * BUG-20261219-53: the session of a login the runtime answers itself (it redirects) holds the login from the moment
     * the runtime says so, before the end of the request marks it: no creation ends it while that request runs.
     */
    @Test
    void theSessionOfALoginTheRuntimeAnswersIsNotEndedWhileTheLoginRuns() throws Exception {
        var model = WebAppModel.builder("/")
                .servlet(new ServletDecl("who", Who.class, Who::new, List.of("/open", "/admin/*"), Map.of(), -1, false))
                .listener(new WebAppModel.ListenerDecl(CreatesAtTheEndOfTheLogin.class, CreatesAtTheEndOfTheLogin::new))
                .securityConstraints(List.of(constraint(List.of("/admin/*"), List.of(), List.of(), List.of("admin"), null)))
                .loginConfig(new LoginConfigDef("BASIC", "Corp", null, null))
                .build();
        CreatesAtTheEndOfTheLogin.outcomes.clear();
        try (var app = new SecureApp(model, DeployOptions.defaults(SecureApp.class.getClassLoader())
                .withSecurity(with(new TellingLogins()))
                .withRequestLimits(RequestLimits.DEFAULTS.withMaxActiveSessions(1)))) {
            CreatesAtTheEndOfTheLogin.manager = app.deployment.sessionManager();

            assertEquals(302, app.get("/open?login").statusCode());

            List<String> outcomes = List.copyOf(CreatesAtTheEndOfTheLogin.outcomes);
            assertEquals(List.of("TooManySessionsException"), outcomes);
            assertEquals("user=alice type=FORM admin=true", app.get("/open").body(), "the login kept its session");
        }
    }
}
