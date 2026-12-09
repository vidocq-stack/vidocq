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
package io.vidocq.foy.internal.security;

import io.vidocq.foy.internal.LogCapture;
import io.vidocq.foy.internal.boot.DeployOptions;
import io.vidocq.foy.internal.boot.WebAppModel;
import io.vidocq.foy.internal.http.RequestLimits;
import io.vidocq.foy.internal.boot.WebAppModel.ServletDecl;
import io.vidocq.foy.internal.session.SessionManager;
import io.vidocq.foy.internal.webxml.SecurityDefs.LoginConfigDef;
import io.vidocq.foy.internal.webxml.SecurityDefs.SecurityConstraintDef;
import io.vidocq.foy.spi.security.IdentityStore;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.vidocq.foy.internal.security.SecureApp.constraint;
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
                case "/held" -> {
                    held.countDown();
                    try {
                        if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    var s = req.getSession(false);
                    w.write("user=" + req.getRemoteUser() + " session=" + (s == null ? null : s.getId()));
                }
                default -> w.write("user=" + req.getRemoteUser() + " type=" + req.getAuthType()
                        + " cart=" + (req.getSession(false) == null ? null : req.getSession(false).getAttribute("cart")));
            }
        }
    }

    /** {@code /held}: signalled once it holds, waits for {@link #release}. */
    static volatile CountDownLatch held = new CountDownLatch(0);
    static volatile CountDownLatch release = new CountDownLatch(0);

    private static WebAppModel formModel(List<SecurityConstraintDef> constraints) {
        return WebAppModel.builder("/")
                .servlet(new ServletDecl("page", Page.class, Page::new,
                        List.of("/login", "/error", "/put", "/open", "/held", "/param", "/secure/*"), Map.of(), -1, false))
                .securityConstraints(constraints)
                .loginConfig(new LoginConfigDef("FORM", null, "/login", "/error"))
                .build();
    }

    private static SecureApp formApp() {
        return new SecureApp(formModel(List.of(
                constraint(List.of("/secure/*"), List.of(), List.of(), List.of("admin"), null))));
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
        try (var app = formApp()) {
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
        try (var log = LogCapture.of("io.vidocq.foy"); var app = formApp()) {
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
