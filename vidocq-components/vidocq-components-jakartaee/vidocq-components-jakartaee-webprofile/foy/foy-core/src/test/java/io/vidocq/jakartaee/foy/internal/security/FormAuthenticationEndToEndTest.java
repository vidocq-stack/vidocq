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

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.jakartaee.foy.internal.LogCapture;
import io.vidocq.jakartaee.foy.internal.boot.DeployOptions;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.internal.http.RequestLimits;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ListenerDecl;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import io.vidocq.jakartaee.foy.internal.session.SessionManager;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.LoginConfigDef;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.SecurityConstraintDef;
import io.vidocq.jakartaee.foy.spi.security.IdentityStore;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.SessionTrackingMode;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.vidocq.jakartaee.foy.internal.security.SecureApp.constraint;
import static org.junit.jupiter.api.Assertions.*;

class FormAuthenticationEndToEndTest {

    public static class Page extends HttpServlet {
        @Override protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String p = req.getServletPath();
            var w = resp.getWriter();
            switch (p) {
                case "/login" -> w.write("LOGIN PAGE");
                case "/error" -> w.write("LOGIN ERROR");
                case "/put" -> { req.getSession().setAttribute("cart", "1"); w.write("put"); }
                case "/param" -> w.write("a=" + req.getParameter("a"));
                case "/slow" -> {
                    String outcome = "a=" + req.getParameter("a")
                            + " valid=" + req.isRequestedSessionIdValid()
                            + " session=" + (req.getSession(false) == null ? "none" : "kept");
                    slowOutcomes.add(outcome);
                    w.write(outcome);
                }
                case "/held-session" -> {
                    req.getSession(true).setAttribute("cart", "1");
                    hold();
                    w.write("user=" + req.getRemoteUser() + " session=" + (req.getSession(false) != null));
                }
                case "/held" -> {
                    hold();
                    var s = req.getSession(false);
                    w.write("user=" + req.getRemoteUser() + " session=" + (s == null ? null : s.getId()));
                }
                default -> w.write("user=" + req.getRemoteUser() + " type=" + req.getAuthType()
                        + " cart=" + (req.getSession(false) == null ? null : req.getSession(false).getAttribute("cart")));
            }
        }

        private static void hold() {
            held.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** {@code /held}: signalled once it holds, waits for {@link #release}. */
    static volatile CountDownLatch held = new CountDownLatch(0);
    static volatile CountDownLatch release = new CountDownLatch(0);

    private static WebAppModel formModel(List<SecurityConstraintDef> constraints) {
        return formModelBuilder(constraints).build();
    }

    private static WebAppModel.Builder formModelBuilder(List<SecurityConstraintDef> constraints) {
        return WebAppModel.builder("/")
                .servlet(new ServletDecl("page", Page.class, Page::new,
                        List.of("/login", "/error", "/put", "/open", "/held", "/param", "/slow", "/secure/*"), Map.of(),
                        -1, false))
                .securityConstraints(constraints)
                .loginConfig(new LoginConfigDef("FORM", null, "/login", "/error"));
    }

    private static List<SecurityConstraintDef> adminOnlySecure() {
        return List.of(constraint(List.of("/secure/*"), List.of(), List.of(), List.of("admin"), null));
    }

    private static SecureApp formApp() {
        return new SecureApp(formModel(adminOnlySecure()));
    }

    /** {@link #formApp()} with the {@code COOKIE} and {@code URL} tracking modes, which the application asks for. */
    private static SecureApp formAppWithUrlTracking() {
        return new SecureApp(formModelBuilder(adminOnlySecure())
                .trackingModes(EnumSet.of(SessionTrackingMode.COOKIE, SessionTrackingMode.URL)).build());
    }

    @Test
    void protectedGetForwardsToTheLoginPage() throws Exception {
        try (var app = formApp()) {
            var r = app.get("/secure/page?x=1");
            assertEquals(200, r.statusCode());
            assertEquals("LOGIN PAGE", r.body());
            assertTrue(r.headers().firstValue("Location").isEmpty());
            assertNotNull(app.sessionId(), "the saved target lives in a session");
        }
    }

    @Test
    void theLoginPageServedAtTheProtectedUrlIsNeverCached() throws Exception {
        try (var app = formApp()) {
            var r = app.get("/secure/page");
            assertEquals("LOGIN PAGE", r.body());
            // The login page answers 200 at the protected URL: a cache must not keep it there.
            assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(null));
            assertEquals("no-cache", r.headers().firstValue("Pragma").orElse(null));
        }
    }

    @Test
    void theErrorPageIsNeverCachedEither() throws Exception {
        try (var app = formApp()) {
            app.get("/secure/page");
            var r = app.postForm("/j_security_check", "j_username=alice&j_password=wrong");
            assertEquals("LOGIN ERROR", r.body());
            assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(null));
        }
    }

    @Test
    void loginRotatesTheSessionAndKeepsItsAttributes() throws Exception {
        try (var app = formApp()) {
            app.get("/put");
            app.get("/secure/page?x=1");
            String before = app.sessionId();
            var login = app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");
            assertEquals(302, login.statusCode());
            URI location = URI.create(login.headers().firstValue("Location").orElseThrow());
            // S-2: the session id travels in a cookie, so the redirect does not carry it.
            assertEquals("/secure/page", location.getPath());
            assertEquals("x=1", location.getQuery());
            String after = app.sessionId();
            assertNotEquals(before, after, "session id rotated");
            var page = app.get("/secure/page?x=1");
            assertEquals("user=alice type=FORM cart=1", page.body());
            assertEquals("LOGIN PAGE", app.getWithSession("/secure/page", before).body(),
                    "the old id no longer authenticates");
        }
    }

    /**
     * BUG-20261206-106: a request held open on the pre-login id (a planted one) while the victim
     * logs in neither receives the new id nor reaches the authenticated session, although the
     * FORM mechanism looked for a cached identity in that session when the request arrived.
     */
    @Test
    void aRequestHeldOnThePreLoginIdGetsNeitherTheNewIdNorTheSession() throws Exception {
        try (var app = formApp(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            app.get("/put");
            app.get("/secure/page");
            String before = app.sessionId();
            held = new CountDownLatch(1);
            release = new CountDownLatch(1);
            try {
                var heldReply = executor.submit(() -> app.getWithSession("/held", before));
                assertTrue(held.await(10, TimeUnit.SECONDS), "the held request reached the servlet");
                var login = app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");
                assertEquals(302, login.statusCode());
                String after = app.sessionId();
                assertNotEquals(before, after, "session id rotated");
                release.countDown();
                var r = heldReply.get(10, TimeUnit.SECONDS);
                assertEquals("user=null session=null", r.body());
                assertEquals(List.of(), r.headers().allValues("Set-Cookie"));
                assertEquals("user=alice type=FORM cart=1", app.get("/secure/page").body(),
                        "the victim stays logged in");
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void aClientTrackedByUrlGetsTheRotatedIdInTheRedirect() throws Exception {
        try (var app = formAppWithUrlTracking()) {
            HttpClient noCookies = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
            var challenge = noCookies.send(app.request("/secure/page?x=1").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals("LOGIN PAGE", challenge.body());
            String before = challenge.headers().allValues("Set-Cookie").stream()
                    .filter(c -> c.startsWith(SessionManager.COOKIE_NAME + "="))
                    .map(c -> c.substring(SessionManager.COOKIE_NAME.length() + 1).split(";", 2)[0])
                    .findFirst().orElseThrow();
            var login = noCookies.send(app.request("/j_security_check;jsessionid=" + before)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("j_username=alice&j_password=a-secret")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(302, login.statusCode());
            URI location = URI.create(login.headers().firstValue("Location").orElseThrow());
            assertTrue(location.getPath().startsWith("/secure/page;jsessionid="), location.toString());
            String after = location.getPath().substring("/secure/page;jsessionid=".length());
            assertNotEquals(before, after, "session id rotated");
            assertEquals("x=1", location.getQuery());
            var page = noCookies.send(app.request(location.getRawPath() + "?" + location.getRawQuery()).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals("user=alice type=FORM cart=null", page.body());
        }
    }

    @Test
    void theEmbedderMayKeepTheSessionIdOnLogin() throws Exception {
        var model = formModel(List.of(constraint(List.of("/secure/*"), List.of(), List.of(), List.of("admin"), null)));
        var settings = SecuritySettings.DEFAULTS.withIdentityStore(SecureApp.USERS).withRotateSessionIdOnLogin(false);
        try (var app = new SecureApp(model, settings)) {
            app.get("/secure/page");
            String before = app.sessionId();
            assertEquals(302, app.postForm("/j_security_check", "j_username=alice&j_password=a-secret").statusCode());
            assertEquals(before, app.sessionId());
            assertEquals("user=alice type=FORM cart=null", app.get("/secure/page").body());
        }
    }

    @Test
    void wrongPasswordForwardsToTheErrorPage() throws Exception {
        try (var app = formApp()) {
            app.get("/secure/page");
            var r = app.postForm("/j_security_check", "j_username=alice&j_password=nope");
            assertEquals("LOGIN ERROR", r.body());
            assertEquals("LOGIN PAGE", app.get("/secure/page").body());
        }
    }

    @Test
    void theLoginActionIsPostOnly() throws Exception {
        try (var app = formApp()) {
            var r = app.get("/j_security_check?j_username=alice&j_password=a-secret");
            assertEquals(405, r.statusCode());
            assertEquals("POST", r.headers().firstValue("Allow").orElse(""));
            assertEquals("LOGIN PAGE", app.get("/secure/page").body());
        }
    }

    @Test
    void noSavedTargetRedirectsToTheContextRoot() throws Exception {
        try (var app = formApp()) {
            var r = app.send(app.request("/j_security_check")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Referer", "http://evil.example/")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "j_username=alice&j_password=a-secret&redirect=http%3A%2F%2Fevil.example%2F")));
            assertEquals(302, r.statusCode());
            URI location = URI.create(r.headers().firstValue("Location").orElseThrow());
            assertEquals("127.0.0.1", location.getHost());
            assertEquals("/", location.getPath());
        }
    }

    @Test
    void protectedPostIsNotReplayed() throws Exception {
        try (var app = formApp()) {
            assertEquals("LOGIN PAGE", app.postForm("/secure/order", "qty=1").body());
            var login = app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");
            assertEquals("/", URI.create(login.headers().firstValue("Location").orElseThrow()).getPath());
        }
    }

    @Test
    void theIdentityFollowsTheSessionToUnprotectedPages() throws Exception {
        try (var app = formApp()) {
            app.get("/secure/page");
            app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");
            assertEquals("user=alice type=FORM cart=null", app.get("/open").body());
        }
    }

    @Test
    void aUserWithoutTheRoleGets403AfterLogin() throws Exception {
        try (var app = formApp()) {
            app.get("/secure/page");
            app.postForm("/j_security_check", "j_username=bob&j_password=b-secret");
            assertEquals(403, app.get("/secure/page").statusCode());
        }
    }

    @Test
    void aBasicHeaderDoesNotAuthenticateAFormApplication() throws Exception {
        try (var app = formApp()) {
            assertEquals("LOGIN PAGE", app.send("GET", "/secure/page", "alice:a-secret").body());
        }
    }

    @Test
    void aConfidentialApplicationRefusesCredentialsOverPlainHttp() throws Exception {
        // S-6: the transport guarantee is checked before the login action; the store is never asked.
        var calls = new AtomicInteger();
        IdentityStore counting = (user, password) -> {
            calls.incrementAndGet();
            return SecureApp.USERS.validate(user, password);
        };
        var model = formModel(List.of(
                constraint(List.of("/*"), List.of(), List.of(), null, "CONFIDENTIAL")));
        try (var app = new SecureApp(model, SecuritySettings.DEFAULTS.withIdentityStore(counting))) {
            var r = app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");
            assertEquals(403, r.statusCode());
            assertTrue(r.headers().firstValue("Location").isEmpty());
            assertEquals(0, calls.get(), "credentials sent over plain HTTP are never validated");
        }
    }

    @Test
    void aConfidentialApplicationWithAnHttpsPortRedirectsTheLoginActionWithoutValidating() throws Exception {
        // S-6 with a redirect: the client is sent to HTTPS, the plain-HTTP credentials are dropped unread.
        var calls = new AtomicInteger();
        IdentityStore counting = (user, password) -> {
            calls.incrementAndGet();
            return SecureApp.USERS.validate(user, password);
        };
        var model = formModel(List.of(
                constraint(List.of("/*"), List.of(), List.of(), null, "CONFIDENTIAL")));
        var settings = SecuritySettings.DEFAULTS.withIdentityStore(counting).withConfidentialPort(8443);
        try (var app = new SecureApp(model, settings)) {
            var r = app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");
            assertEquals(302, r.statusCode());
            assertEquals("https://127.0.0.1:8443/j_security_check", r.headers().firstValue("Location").orElse(""));
            assertEquals(0, calls.get(), "credentials sent over plain HTTP are never validated");
        }
    }

    @Test
    void passwordNeverLogged() throws Exception {
        // Every Foy logger (bridge, deployer, CredentialCheck, WebSecurity), every level's attached exception.
        try (var log = LogCapture.of("io.vidocq.jakartaee.foy"); var app = formApp()) {
            app.get("/secure/page");
            assertEquals(302, app.postForm("/j_security_check", "j_username=alice&j_password=a-secret").statusCode());
            assertEquals("LOGIN ERROR",
                    app.postForm("/j_security_check", "j_username=alice&j_password=wrong-secret").body());
            List<String> logged = new ArrayList<>(log.warnings());
            for (Throwable t : log.thrown()) logged.add(String.valueOf(t));
            for (String w : logged) {
                assertFalse(w.contains("a-secret") || w.contains("wrong-secret"), w);
            }
        }
    }

    /** {@code count} filler pairs after {@code head}: a form of {@code count} parameters more. */
    private static String withFiller(String head, int count) {
        var form = new StringBuilder(head);
        for (int i = 0; i < count; i++) form.append("&f").append(i).append('=');
        return form.toString();
    }

    /**
     * BUG-20261206-108: the login form is parsed before any authentication, so it meets the
     * parameter limit first. Within the limit the login works; beyond, the client gets 400 and the
     * credentials are never validated.
     */
    @Test
    void aLoginFormAboveTheParameterLimitIsABadRequest() throws Exception {
        var calls = new AtomicInteger();
        IdentityStore counting = (user, password) -> {
            calls.incrementAndGet();
            return SecureApp.USERS.validate(user, password);
        };
        var model = formModel(List.of(constraint(List.of("/secure/*"), List.of(), List.of(), List.of("admin"), null)));
        try (var app = new SecureApp(model, SecuritySettings.DEFAULTS.withIdentityStore(counting))) {
            app.get("/secure/page");
            var refused = app.postForm("/j_security_check", withFiller("j_username=alice&j_password=a-secret", 999));
            assertEquals(400, refused.statusCode());
            assertEquals(0, calls.get(), "the credentials are never validated");
            assertEquals("LOGIN PAGE", app.get("/secure/page").body(), "not logged in");

            var accepted = app.postForm("/j_security_check", withFiller("j_username=alice&j_password=a-secret", 998));
            assertEquals(302, accepted.statusCode(), "1,000 parameters are within the default limit");
            assertEquals("user=alice type=FORM cart=null", app.get("/secure/page").body());
        }
    }

    @Test
    void aServletThatReadsTooManyParametersAnswersABadRequest() throws Exception {
        try (var app = formApp()) {
            assertEquals("a=1", app.postForm("/param", withFiller("a=1", 999)).body());
            var r = app.postForm("/param", withFiller("a=1", 1000));
            assertEquals(400, r.statusCode());
            assertFalse(r.body().contains("a=1"), r.body());
        }
    }

    /** A FORM application whose live sessions are bounded to {@code maxActiveSessions}. */
    private static SecureApp formAppWithSessionLimit(int maxActiveSessions) {
        var model = formModel(List.of(constraint(List.of("/secure/*"), List.of(), List.of(), List.of("admin"), null)));
        return new SecureApp(model, DeployOptions.defaults(SecureApp.class.getClassLoader())
                .withSecurity(SecuritySettings.DEFAULTS.withIdentityStore(SecureApp.USERS))
                .withRequestLimits(RequestLimits.DEFAULTS.withMaxActiveSessions(maxActiveSessions)));
    }

    /**
     * BUG-20261206-110: each anonymous GET of a protected URL creates a session to save its target. Clients that
     * never send the cookie back no longer grow the sessions beyond the limit, and never end a logged-in user's.
     */
    @Test
    void anonymousChallengesCannotGrowTheSessionsBeyondTheLimit() throws Exception {
        try (var app = formAppWithSessionLimit(5)) {
            app.get("/put");
            app.get("/secure/page");
            assertEquals(302, app.postForm("/j_security_check", "j_username=alice&j_password=a-secret").statusCode());

            for (int i = 0; i < 40; i++) {
                var r = app.getWithoutCookies("/secure/page?flood=" + i);
                assertEquals(200, r.statusCode());
                assertEquals("LOGIN PAGE", r.body());
                assertTrue(r.headers().firstValue("Set-Cookie").isPresent(), "each challenge still saves its target");
            }

            assertEquals(5, app.deployment.sessionManager().store().size());
            assertEquals("user=alice type=FORM cart=1", app.get("/secure/page").body(),
                    "the logged-in user keeps the session and its attributes");
        }
    }

    @Test
    void aChallengeAtTheLimitWithNothingToEvictIsServiceUnavailable() throws Exception {
        try (var app = formAppWithSessionLimit(1)) {
            app.get("/put");
            app.get("/secure/page");
            assertEquals(302, app.postForm("/j_security_check", "j_username=alice&j_password=a-secret").statusCode());

            var refused = app.getWithoutCookies("/secure/page");

            assertEquals(503, refused.statusCode());
            assertTrue(refused.headers().firstValue("Set-Cookie").isEmpty());
            assertEquals("user=alice type=FORM cart=1", app.get("/secure/page").body());
        }
    }

    /**
     * At the limit, an anonymous session its client joined, attributes included, makes room for a new client: only a
     * login keeps a session.
     */
    @Test
    void aServletAskingForASessionAtTheLimitEndsTheLeastRecentlyUsedAnonymousOne() throws Exception {
        try (var app = formAppWithSessionLimit(1)) {
            assertEquals("put", app.get("/put").body());
            assertEquals("put", app.get("/put").body(), "the client joins its session");
            String cart = app.sessionId();

            assertEquals("put", app.getWithoutCookies("/put").body(), "the new client is served");

            assertEquals(1, app.deployment.sessionManager().store().size());
            assertTrue(app.deployment.sessionManager().store().get(cart).isEmpty(), "the anonymous cart made room");
        }
    }

    /**
     * Two requests per session: every anonymous client stores an attribute and joins its session, as a Jakarta
     * Security FORM mechanism does with the page it saves, or a session-scoped bean. At the limit, the least
     * recently used of them makes room for a new client, never the logged-in user's.
     */
    @Test
    void anonymousClientsThatJoinTheirSessionStillMakeRoomButNeverTheLoggedInUser() throws Exception {
        try (var app = formAppWithSessionLimit(3)) {
            app.get("/secure/page");
            assertEquals(302, app.postForm("/j_security_check", "j_username=alice&j_password=a-secret").statusCode());

            for (int i = 0; i < 10; i++) {
                try (var other = app.newClient()) {
                    assertEquals(200, app.get(other, "/secure/page?client=" + i).statusCode());
                    assertEquals("put", app.get(other, "/put").body(), "it joins its session, with an attribute");
                    assertEquals("put", app.get(other, "/put").body());
                }
            }

            assertEquals(3, app.deployment.sessionManager().store().size());
            assertEquals("user=alice type=FORM cart=null", app.get("/secure/page").body());
        }
    }

    /**
     * BUG-20261214-27: a login form whose body arrives slowly does not hold its session in use while it is read. At
     * the limit, a session in use never makes room; a client that trickled the body of a login on each of its
     * anonymous sessions kept every new visitor out ({@code 503}) for as long as it kept sending.
     */
    @Test
    void aLoginFormStillArrivingDoesNotHoldItsSessionInUse() throws Exception {
        // The body closes first: it releases a read still waiting before the executor waits for its task.
        try (var app = formAppWithSessionLimit(1); var executor = Executors.newVirtualThreadPerTaskExecutor();
             var body = new TrickledBody("j_username=alice&j_password=a-secret")) {
            app.get("/secure/page");
            String session = app.sessionId();
            var login = executor.submit(() -> app.deployment.handler()
                    .handle(new SlowPost("/j_security_check", session, body)));
            assertTrue(body.reading.await(10, TimeUnit.SECONDS), "the container reads the login form");

            var visitor = app.getWithoutCookies("/secure/page");

            assertEquals(200, visitor.statusCode(), "a new visitor gets a session while the form arrives");
            assertEquals("LOGIN PAGE", visitor.body());
            body.release.countDown();
            assertEquals(302, login.get(10, TimeUnit.SECONDS).status().code(), "the login itself succeeds");
        }
    }

    /**
     * BUG-20261214-27: a login form above maxFormBodySize is refused as before, the credentials never validated,
     * although the container now reads it before the session access. The refusal fails the security check closed,
     * which answers {@code 500}, as it did when the form was read inside the check.
     */
    @Test
    void aLoginFormAboveTheFormBodyLimitIsStillRefused() throws Exception {
        var calls = new AtomicInteger();
        IdentityStore counting = (user, password) -> {
            calls.incrementAndGet();
            return SecureApp.USERS.validate(user, password);
        };
        var model = formModel(List.of(constraint(List.of("/secure/*"), List.of(), List.of(), List.of("admin"), null)));
        try (var app = new SecureApp(model, DeployOptions.defaults(SecureApp.class.getClassLoader())
                .withSecurity(SecuritySettings.DEFAULTS.withIdentityStore(counting))
                .withRequestLimits(RequestLimits.DEFAULTS.withMaxFormBodySize(64)))) {
            app.get("/secure/page");
            var refused = app.postForm("/j_security_check", "j_username=alice&j_password=a-secret&f=" + "x".repeat(64));
            assertEquals(500, refused.statusCode());
            assertEquals(0, calls.get(), "the credentials are never validated");
            assertEquals("LOGIN PAGE", app.get("/secure/page").body(), "not logged in");
            assertEquals(302, app.postForm("/j_security_check", "j_username=alice&j_password=a-secret").statusCode());
        }
    }

    /** Sets UTF-8 as the request encoding of every request, as a listener may before any parameter is read. */
    public static class Utf8Requests implements ServletRequestListener {
        @Override public void requestInitialized(ServletRequestEvent event) {
            try {
                event.getServletRequest().setCharacterEncoding("UTF-8");
            } catch (java.io.UnsupportedEncodingException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /**
     * BUG-20261214-27: the login form is read before the request listeners run, but decoded only when the
     * credentials are asked for: an encoding a listener sets still applies to non-ASCII credentials.
     */
    @Test
    void anEncodingARequestListenerSetsStillAppliesToTheLoginForm() throws Exception {
        try (var app = nonAsciiUserApp(true)) {
            app.get("/secure/page");
            var login = app.postForm("/j_security_check", NON_ASCII_LOGIN);
            assertEquals(302, login.statusCode(), "decoded as ISO-8859-1, the credentials would not match: "
                    + login.body());
            String page = app.get("/secure/page").body();
            assertTrue(page.startsWith("user=zo") && page.endsWith(" type=FORM cart=null"), page);
        }
    }

    /** Without the listener, the same form is decoded as ISO-8859-1 and the credentials do not match. */
    @Test
    void withoutTheListenerTheSameLoginFormIsDecodedAsIso88591() throws Exception {
        try (var app = nonAsciiUserApp(false)) {
            app.get("/secure/page");
            assertEquals("LOGIN ERROR", app.postForm("/j_security_check", NON_ASCII_LOGIN).body());
        }
    }

    /** The credentials of the user {@code zoé}, password {@code päss}, encoded in UTF-8. */
    private static final String NON_ASCII_LOGIN = "j_username=zo%C3%A9&j_password=p%C3%A4ss";

    /** A FORM application whose one user has a non-ASCII name and password, with {@link Utf8Requests} or not. */
    private static SecureApp nonAsciiUserApp(boolean utf8Listener) {
        var builder = WebAppModel.builder("/")
                .servlet(new ServletDecl("page", Page.class, Page::new, List.of("/login", "/error", "/secure/*"),
                        Map.of(), -1, false))
                .securityConstraints(List.of(constraint(List.of("/secure/*"), List.of(), List.of(), List.of("admin"),
                        null)))
                .loginConfig(new LoginConfigDef("FORM", null, "/login", "/error"));
        if (utf8Listener) builder.listener(new ListenerDecl(Utf8Requests.class, Utf8Requests::new));
        IdentityStore users = InMemoryIdentityStore.builder()
                .user("zoé", "päss".toCharArray(), "admin").build();
        return new SecureApp(builder.build(), SecuritySettings.DEFAULTS.withIdentityStore(users));
    }

    /** A form body that signals its first read, then delivers nothing until released. */
    private static final class TrickledBody extends InputStream {
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final InputStream content;
        final int length;

        TrickledBody(String form) {
            byte[] bytes = form.getBytes(StandardCharsets.ISO_8859_1);
            this.content = new ByteArrayInputStream(bytes);
            this.length = bytes.length;
        }

        private void awaitRelease() throws IOException {
            reading.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("the body was never released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException(e.getMessage());
            }
        }

        @Override public int read() throws IOException {
            awaitRelease();
            return content.read();
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            awaitRelease();
            return content.read(b, off, len);
        }

        /** Releases a read still waiting: the test never leaves the container's thread parked. */
        @Override public void close() {
            release.countDown();
        }
    }

    /** What each {@code /slow} request said once its form arrived. */
    static final java.util.Queue<String> slowOutcomes = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** The session id a response's {@code Set-Cookie} names. */
    private static String sessionSetBy(HttpResponse<String> response) {
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        String prefix = SessionManager.COOKIE_NAME + "=";
        assertTrue(cookie.startsWith(prefix), cookie);
        int end = cookie.indexOf(';');
        return cookie.substring(prefix.length(), end < 0 ? cookie.length() : end);
    }

    /** A login posted by {@code client}, a client of {@link SecureApp#newClient()}. */
    private static HttpResponse<String> login(SecureApp app, HttpClient client) throws Exception {
        return client.send(app.request("/j_security_check")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("j_username=alice&j_password=a-secret")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /**
     * BUG-20261219-53: anonymous clients that keep their sessions in use by trickling request bodies to a form servlet
     * fill the live session limit. A session in use no longer stays out of reach: an anonymous one makes room, the
     * least recently used first, so a new visitor gets a session and a FORM login succeeds. The request that used an
     * ended session runs to its end and finds no session any more ({@code getSession(false)} is {@code null}).
     */
    @Test
    void anonymousSessionsHeldInUseBySlowBodiesStillLetNewVisitorsInAndLogIn() throws Exception {
        int limit = 3;
        slowOutcomes.clear();
        // The bodies close first: they release the reads still waiting before the executor waits for its tasks.
        try (var app = formAppWithSessionLimit(limit); var executor = Executors.newVirtualThreadPerTaskExecutor();
             var bodies = new TrickledBodies()) {
            List<java.util.concurrent.Future<io.vidocq.transport.chappe.api.Response>> slow = new ArrayList<>();
            for (int i = 0; i < limit; i++) {
                String session = sessionSetBy(app.getWithoutCookies("/secure/page?i=" + i));
                var body = new TrickledBody("a=" + i);
                bodies.add(body);
                var post = new SlowPost("/slow", session, body);
                slow.add(executor.submit(() -> app.deployment.handler().handle(post)));
                assertTrue(body.reading.await(10, TimeUnit.SECONDS), "the servlet reads the form");
            }
            assertEquals(limit, app.deployment.sessionManager().store().size(), "every session is in use");

            try (var visitor = app.newClient()) {
                var challenge = app.get(visitor, "/secure/page");
                assertEquals(200, challenge.statusCode(), "a new visitor gets a session");
                assertEquals("LOGIN PAGE", challenge.body());
                assertEquals(302, login(app, visitor).statusCode(), "and logs in");
                assertEquals("user=alice type=FORM cart=null", app.get(visitor, "/secure/page").body());
            }
            assertEquals(302, app.postForm("/j_security_check", "j_username=alice&j_password=a-secret")
                    .statusCode(), "a login that creates its session succeeds too");

            bodies.close();
            for (var request : slow) assertEquals(200, request.get(10, TimeUnit.SECONDS).status().code());
            List<String> outcomes = List.copyOf(slowOutcomes);
            assertEquals(2, outcomes.stream().filter(o -> o.endsWith("valid=false session=none")).count(),
                    "the two oldest made room while in use: " + outcomes);
            assertEquals(1, outcomes.stream().filter(o -> o.endsWith("valid=true session=kept")).count(),
                    String.valueOf(outcomes));
            assertEquals(limit, app.deployment.sessionManager().store().size());
        }
    }

    /** The slow bodies of a test, each released when the test ends. */
    private static final class TrickledBodies implements AutoCloseable {
        private final List<TrickledBody> bodies = new java.util.concurrent.CopyOnWriteArrayList<>();

        void add(TrickledBody body) { bodies.add(body); }

        @Override public void close() { bodies.forEach(TrickledBody::close); }
    }

    /** BUG-20261219-53: sessions in use by logged-in users still never make room: the new visitor gets {@code 503}. */
    @Test
    void sessionsInUseByLoggedInUsersStillRefuseNewSessions() throws Exception {
        try (var app = formAppWithSessionLimit(1); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            app.get("/secure/page");
            assertEquals(302, app.postForm("/j_security_check", "j_username=alice&j_password=a-secret").statusCode());
            held = new CountDownLatch(1);
            release = new CountDownLatch(1);
            java.util.concurrent.Future<HttpResponse<String>> request;
            try {
                request = executor.submit(() -> app.get("/held"));
                assertTrue(held.await(10, TimeUnit.SECONDS));

                assertEquals(503, app.getWithoutCookies("/secure/page").statusCode());
            } finally {
                release.countDown();
            }
            assertTrue(request.get(10, TimeUnit.SECONDS).body().startsWith("user=alice session="));
        }
    }

    /**
     * BUG-20261219-53: a session an authenticated request uses is never ended under it, even before the end of the
     * request marks it as holding a login (a BASIC caller whose request created it).
     */
    @Test
    void aSessionAnAuthenticatedRequestCreatedIsNotEndedWhileItRuns() throws Exception {
        var model = WebAppModel.builder("/")
                .servlet(new ServletDecl("page", Page.class, Page::new, List.of("/put", "/held-session"), Map.of(), -1,
                        false))
                .securityConstraints(List.of(constraint(List.of("/held-session"), List.of(), List.of(),
                        List.of("admin"), null)))
                .loginConfig(new LoginConfigDef("BASIC", "Corp", null, null))
                .build();
        try (var app = new SecureApp(model, DeployOptions.defaults(SecureApp.class.getClassLoader())
                .withSecurity(SecuritySettings.DEFAULTS.withIdentityStore(SecureApp.USERS))
                .withRequestLimits(RequestLimits.DEFAULTS.withMaxActiveSessions(1)));
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            held = new CountDownLatch(1);
            release = new CountDownLatch(1);
            java.util.concurrent.Future<HttpResponse<String>> request;
            try {
                request = executor.submit(() -> app.send("GET", "/held-session", "alice:a-secret"));
                assertTrue(held.await(10, TimeUnit.SECONDS));

                assertEquals(503, app.getWithoutCookies("/put").statusCode());
            } finally {
                release.countDown();
            }
            assertEquals("user=alice session=true", request.get(10, TimeUnit.SECONDS).body());
        }
    }

    /** {@code POST path} with the session cookie {@code session} and the body {@code form}, sent slowly. */
    private record SlowPost(String path, String session, TrickledBody form) implements Request {
        @Override public HttpMethod method() { return HttpMethod.POST; }
        @Override public URI uri() { return URI.create(path); }
        @Override public String query() { return null; }
        @Override public HttpVersion version() { return HttpVersion.HTTP_1_1; }
        @Override public Headers headers() {
            return Headers.builder()
                    .add("Host", "localhost")
                    .add("Content-Type", "application/x-www-form-urlencoded")
                    .add("Content-Length", Integer.toString(form.length))
                    .add("Cookie", SessionManager.COOKIE_NAME + "=" + session)
                    .build();
        }
        @Override public Body body() { return Body.of(form, form.length); }
        @Override public Map<String, String> pathParams() { return Map.of(); }
        @Override public Map<String, String> queryParams() { return Map.of(); }
    }

    /** BUG-20261206-110: a target longer than 4,096 characters is not saved, so no session is made for it. */
    @Test
    void aTargetTooLongToSaveCreatesNoSessionAndTheLoginLandsOnTheRoot() throws Exception {
        try (var app = formApp()) {
            var challenge = app.get("/secure/page?x=" + "a".repeat(4_096));
            assertEquals("LOGIN PAGE", challenge.body());
            assertNull(app.sessionId(), "nothing to save, no session");

            var login = app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");
            assertEquals(302, login.statusCode());
            assertEquals("/", URI.create(login.headers().firstValue("Location").orElseThrow()).getPath());
        }
    }

    @Test
    void aTargetOfAtMost4096CharactersIsStillSaved() throws Exception {
        try (var app = formApp()) {
            String target = "/secure/page?x=" + "a".repeat(4_096 - "/secure/page?x=".length());
            assertEquals(4_096, target.length());
            app.get(target);
            var login = app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");
            URI location = URI.create(login.headers().firstValue("Location").orElseThrow());
            assertEquals(target, location.getRawPath() + "?" + location.getRawQuery());
        }
    }

    /** A target too long to save drops one an earlier challenge saved: the login must not land there instead. */
    @Test
    void aTargetTooLongDropsTheTargetSavedBefore() throws Exception {
        try (var app = formApp()) {
            app.get("/secure/first");
            app.get("/secure/page?x=" + "a".repeat(4_096));
            var login = app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");
            assertEquals("/", URI.create(login.headers().firstValue("Location").orElseThrow()).getPath());
        }
    }
}
