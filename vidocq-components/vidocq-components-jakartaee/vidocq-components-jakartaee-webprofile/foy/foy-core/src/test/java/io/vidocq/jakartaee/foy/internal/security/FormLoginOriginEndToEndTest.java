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

import io.vidocq.jakartaee.foy.internal.LogCapture;
import io.vidocq.jakartaee.foy.internal.boot.DeployOptions;
import io.vidocq.jakartaee.foy.internal.boot.WebAppDeployer;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.LoginConfigDef;
import io.vidocq.jakartaee.foy.spi.security.RequestAuthentication;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static io.vidocq.jakartaee.foy.internal.security.SecureApp.constraint;
import static org.junit.jupiter.api.Assertions.*;

/**
 * BUG-20261219-52: a login posted to {@code j_security_check} from another site is refused before its credentials
 * are read, so a page of another site cannot log the browser of a visitor into the account it chose.
 */
class FormLoginOriginEndToEndTest {

    private static final String CREDENTIALS = "j_username=alice&j_password=a-secret";

    public static class Page extends HttpServlet {
        @Override protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.getWriter().write(switch (req.getServletPath()) {
                case "/login" -> "LOGIN PAGE";
                case "/error" -> "LOGIN ERROR";
                default -> "user=" + req.getRemoteUser();
            });
        }
    }

    private static WebAppModel formModel(Map<String, String> contextParams) {
        var builder = WebAppModel.builder("/")
                .servlet(new ServletDecl("page", Page.class, Page::new, List.of("/login", "/error", "/secure/*"),
                        Map.of(), -1, false))
                .securityConstraints(List.of(constraint(List.of("/secure/*"), List.of(), List.of(), List.of("admin"),
                        null)))
                .loginConfig(new LoginConfigDef("FORM", null, "/login", "/error"));
        contextParams.forEach(builder::contextParam);
        return builder.build();
    }

    private static SecureApp formApp() {
        return new SecureApp(formModel(Map.of()));
    }

    /** A login post carrying {@code headers}, name then value. */
    private static HttpResponse<String> login(SecureApp app, String... headers) throws Exception {
        return loginAt(app, "/j_security_check", headers);
    }

    /** A login post to {@code path} carrying {@code headers}, name then value. */
    private static HttpResponse<String> loginAt(SecureApp app, String path, String... headers) throws Exception {
        HttpRequest.Builder b = app.request(path)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(CREDENTIALS));
        for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return app.send(b);
    }

    private static String serverOrigin(SecureApp app) {
        return "http://127.0.0.1:" + app.port;
    }

    @Test
    void aCrossSiteLoginIsRefusedAndLeavesTheSessionAsItWas() throws Exception {
        try (var app = formApp()) {
            app.get("/secure/page");
            String before = app.sessionId();

            var refused = login(app, "Sec-Fetch-Site", "cross-site", "Origin", "https://evil.example");

            assertEquals(403, refused.statusCode());
            assertTrue(refused.headers().allValues("Set-Cookie").isEmpty(), "no session was created or changed");
            assertEquals(before, app.sessionId());
            assertEquals("LOGIN PAGE", app.get("/secure/page").body(), "nobody logged in");
        }
    }

    @Test
    void aCrossSiteLoginWithoutASessionCreatesNone() throws Exception {
        try (var app = formApp()) {
            var refused = login(app, "Sec-Fetch-Site", "cross-site");

            assertEquals(403, refused.statusCode());
            assertNull(app.sessionId());
        }
    }

    @Test
    void aLoginFromAForeignOriginIsRefused() throws Exception {
        try (var app = formApp()) {
            assertEquals(403, login(app, "Origin", "https://evil.example").statusCode());
            assertEquals(403, login(app, "Origin", "https://127.0.0.1:" + app.port).statusCode(), "another scheme");
            assertNull(app.sessionId());
        }
    }

    /** The check reads the canonical path, as the login action does: dot segments and path parameters change nothing. */
    @Test
    void aCrossSiteLoginOnAnotherSpellingOfTheLoginActionIsRefused() throws Exception {
        try (var app = formApp()) {
            assertEquals(403, loginAt(app, "/x/../j_security_check", "Sec-Fetch-Site", "cross-site").statusCode());
            assertEquals(403, loginAt(app, "/j_security_check;jsessionid=abc", "Sec-Fetch-Site", "cross-site")
                    .statusCode());
            assertEquals("LOGIN PAGE", app.get("/secure/page").body(), "nobody logged in");
        }
    }

    @Test
    void anOriginOnAnotherSchemeOnlyNamesTheTlsTerminatingProxy() throws Exception {
        try (var log = LogCapture.of("io.vidocq.jakartaee.foy"); var app = formApp()) {
            assertEquals(403, login(app, "Origin", "https://127.0.0.1:" + app.port).statusCode());

            String warning = log.warnings().stream().filter(w -> w.contains("j_security_check")).findFirst()
                    .orElseThrow();
            assertTrue(warning.contains("the Origin's scheme differs from the request's: a TLS-terminating proxy"
                    + " must be declared trusted, or set vidocq.servlet.form-login-origin-check=false"), warning);
        }
    }

    @Test
    void aLoginFromTheServerOriginPasses() throws Exception {
        try (var app = formApp()) {
            var login = login(app, "Sec-Fetch-Site", "same-origin", "Origin", serverOrigin(app));

            assertEquals(302, login.statusCode());
            assertEquals("user=alice", app.get("/secure/page").body());
        }
    }

    @Test
    void sameSiteAndUserInitiatedLoginsPass() throws Exception {
        try (var app = formApp()) {
            assertEquals(302, login(app, "Sec-Fetch-Site", "same-site").statusCode());
            assertEquals(302, login(app, "Sec-Fetch-Site", "none").statusCode());
            assertEquals(302, login(app, "Origin", "null").statusCode(), "an opaque origin alone passes");
        }
    }

    @Test
    void aLoginWithNeitherHeaderPasses() throws Exception {
        try (var app = formApp()) {
            assertEquals(302, login(app).statusCode());
            assertEquals("user=alice", app.get("/secure/page").body());
        }
    }

    @Test
    void theRefusalIsLoggedOnceAMinuteWithItsValuesEscaped() throws Exception {
        try (var log = LogCapture.of("io.vidocq.jakartaee.foy"); var app = formApp()) {
            login(app, "Sec-Fetch-Site", "cross-site", "Origin", "https://evil.example/" + "x".repeat(300));
            login(app, "Origin", "https://evil.example");

            List<String> refusals = log.warnings().stream().filter(w -> w.contains("j_security_check")).toList();
            assertEquals(1, refusals.size(), refusals.toString());
            String warning = refusals.getFirst();
            assertTrue(warning.contains("'cross-site'"), warning);
            assertTrue(warning.contains("'https://evil.example/xxx"), warning);
            assertTrue(warning.length() < 400, warning);
        }
    }

    @Test
    void theContextParameterTurnsTheCheckOff() throws Exception {
        try (var app = new SecureApp(formModel(Map.of(LoginOrigin.CHECK_PARAMETER, "false")))) {
            assertEquals(302, login(app, "Sec-Fetch-Site", "cross-site", "Origin", "https://evil.example")
                    .statusCode());
        }
    }

    @Test
    void aContextParameterThatIsNotABooleanStopsTheDeployment() {
        var model = formModel(Map.of(LoginOrigin.CHECK_PARAMETER, "maybe"));
        var options = DeployOptions.defaults(SecureApp.class.getClassLoader())
                .withSecurity(SecuritySettings.DEFAULTS.withIdentityStore(SecureApp.USERS));
        var e = assertThrows(RuntimeException.class, () -> WebAppDeployer.deploy(model, options));
        String messages = e + " " + e.getCause();
        assertTrue(messages.contains(LoginOrigin.CHECK_PARAMETER), messages);
    }

    @Test
    void theCheckAlsoGuardsALoginARequestAuthenticationRuntimeAnswers() throws Exception {
        var asked = new AtomicInteger();
        RequestAuthentication hook = (request, response, mandatory) -> {
            asked.incrementAndGet();
            return RequestAuthentication.anonymous();
        };
        var model = WebAppModel.builder("/")
                .servlet(new ServletDecl("page", Page.class, Page::new, List.of("/login"), Map.of(), -1, false))
                .loginConfig(new LoginConfigDef("BASIC", "Corp", null, null))
                .build();
        try (var app = new SecureApp(model, SecuritySettings.DEFAULTS.withIdentityStore(SecureApp.USERS)
                .withRequestAuthentication(hook))) {
            assertEquals(403, login(app, "Sec-Fetch-Site", "cross-site").statusCode());
            assertEquals(403, login(app, "Origin", "https://evil.example").statusCode());
            assertEquals(0, asked.get(), "the runtime never saw the refused logins");

            assertNotEquals(403, login(app, "Origin", serverOrigin(app)).statusCode());
            assertEquals(1, asked.get());
        }
    }
}
