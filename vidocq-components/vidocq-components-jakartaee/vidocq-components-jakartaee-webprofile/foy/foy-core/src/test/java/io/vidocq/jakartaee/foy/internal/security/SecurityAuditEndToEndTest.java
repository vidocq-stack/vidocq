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
import io.vidocq.jakartaee.foy.internal.TlsTestCertificates;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.LoginConfigDef;
import io.vidocq.jakartaee.foy.spi.security.IdentityStore;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;

import static io.vidocq.jakartaee.foy.internal.security.SecureApp.constraint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The events Foy writes on the security audit log {@value SecurityAudit#LOGGER_NAME} (ADR 0002). */
class SecurityAuditEndToEndTest {

    /** {@code /out} logs out, {@code /plogin} logs in with a wrong password; any other path says who calls. */
    public static class Page extends HttpServlet {
        @Override protected void service(HttpServletRequest req, HttpServletResponse resp)
                throws IOException, ServletException {
            switch (req.getServletPath()) {
                case "/out" -> req.logout();
                case "/plogin" -> {
                    try {
                        req.login("alice", "not-hers");
                    } catch (ServletException _) {
                        resp.getWriter().write("refused");
                    }
                }
                default -> resp.getWriter().write("user=" + req.getRemoteUser());
            }
        }
    }

    private static WebAppModel model(String authMethod) {
        return WebAppModel.builder("/")
                .servlet(new ServletDecl("page", Page.class, Page::new,
                        List.of("/login", "/error", "/out", "/plogin", "/admin/*", "/closed/*"), Map.of(), -1, false))
                .securityConstraints(List.of(
                        constraint(List.of("/admin/*"), List.of(), List.of(), List.of("admin"), null),
                        constraint(List.of("/closed/*"), List.of(), List.of(), List.of(), null)))
                .loginConfig(new LoginConfigDef(authMethod, null, "/login", "/error"))
                .build();
    }

    private static LogCapture audit() {
        return LogCapture.of(SecurityAudit.LOGGER_NAME);
    }

    @Test
    void aFormLoginIsLoggedAtInfoAndAFailedOneAtWarningWithoutThePassword() throws Exception {
        try (var app = new SecureApp(model("FORM")); var log = audit()) {
            app.get("/admin/x");
            app.postForm("/j_security_check", "j_username=alice&j_password=wrong-guess");
            app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");

            assertEquals(List.of("event=login outcome=failure mechanism=FORM user=alice remote=127.0.0.1"
                    + " uri=/j_security_check reason=invalid-credentials"), log.warnings());
            assertEquals(List.of("event=login outcome=success mechanism=FORM user=alice remote=127.0.0.1"
                    + " uri=/j_security_check reason=-"), log.infos());
            assertFalse(String.join("\n", log.warnings()).contains("wrong-guess"));
        }
    }

    @Test
    void aFormLoginWithoutAPasswordIsAFailureForWantOfCredentials() throws Exception {
        try (var app = new SecureApp(model("FORM")); var log = audit()) {
            app.postForm("/j_security_check", "j_username=alice");

            assertEquals(List.of("event=login outcome=failure mechanism=FORM user=alice remote=127.0.0.1"
                    + " uri=/j_security_check reason=missing-credentials"), log.warnings());
        }
    }

    /** A login posted from another site is refused before its form is read: no user name. */
    @Test
    void aFormLoginPostedFromAnotherSiteIsAFailure() throws Exception {
        try (var app = new SecureApp(model("FORM")); var log = audit()) {
            assertEquals(403, app.send(app.request("/j_security_check")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Sec-Fetch-Site", "cross-site").header("Origin", "https://elsewhere.example")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("j_username=alice&j_password=x")))
                    .statusCode());

            assertTrue(log.warnings().contains("event=login outcome=failure mechanism=FORM user=- remote=127.0.0.1"
                    + " uri=/j_security_check reason=cross-site"), log.warnings().toString());
        }
    }

    /** A user name is the client's: a line break in it never starts a line of the log. */
    @Test
    void aUserNameThatForgesALineIsEscaped() throws Exception {
        try (var app = new SecureApp(model("FORM")); var log = audit()) {
            app.postForm("/j_security_check", "j_username=eve%0D%0Aevent%3Dlogin+outcome%3Dsuccess&j_password=x");

            String line = log.warnings().getFirst();
            assertFalse(line.contains("\n") || line.contains("\r"), line);
            assertTrue(line.contains("user=\"eve\\u000d\\u000aevent=login outcome=success\""), line);
        }
    }

    @Test
    void aBasicLoginIsLoggedForEachRequestItAuthenticates() throws Exception {
        try (var app = new SecureApp(model("BASIC")); var log = audit()) {
            assertEquals(200, app.send("GET", "/admin/x", "alice:a-secret").statusCode());
            assertEquals(401, app.send("GET", "/admin/x", "alice:wrong-guess").statusCode());

            assertEquals(List.of("event=login outcome=success mechanism=BASIC user=alice remote=127.0.0.1"
                    + " uri=/admin/x reason=-"), log.infos());
            assertEquals(List.of("event=login outcome=failure mechanism=BASIC user=alice remote=127.0.0.1"
                    + " uri=/admin/x reason=invalid-credentials"), log.warnings());
        }
    }

    @Test
    void aBasicHeaderThatCannotBeReadIsAFailure() throws Exception {
        try (var app = new SecureApp(model("BASIC")); var log = audit()) {
            app.send(app.request("/admin/x").header("Authorization", "Basic !!!").GET());
            app.send(app.request("/admin/x").header("Authorization", "Bearer abc").GET());
            app.get("/admin/x");

            assertEquals(List.of("event=login outcome=failure mechanism=BASIC user=- remote=127.0.0.1"
                    + " uri=/admin/x reason=malformed-credentials"), log.warnings(),
                    "another scheme, or no header, is no BASIC attempt");
        }
    }

    @Test
    void aProgrammaticLoginThatFailsIsLogged() throws Exception {
        try (var app = new SecureApp(model("BASIC")); var log = audit()) {
            assertEquals("refused", app.get("/plogin").body());

            assertEquals(List.of("event=login outcome=failure mechanism=BASIC user=alice remote=127.0.0.1"
                    + " uri=/plogin reason=invalid-credentials"), log.warnings());
        }
    }

    @Test
    void aLogoutIsLogged() throws Exception {
        try (var app = new SecureApp(model("FORM")); var log = audit()) {
            app.postForm("/j_security_check", "j_username=alice&j_password=a-secret");
            app.get("/out");
            app.get("/out");

            assertEquals("event=logout outcome=success mechanism=FORM user=alice remote=127.0.0.1 uri=/out reason=-",
                    log.infos().getLast());
            assertEquals(2, log.infos().size(), "a logout of nobody is no event");
        }
    }

    @Test
    void aRequestARoleConstraintRefusesIsLogged() throws Exception {
        try (var app = new SecureApp(model("BASIC")); var log = audit()) {
            assertEquals(403, app.send("GET", "/admin/x", "bob:b-secret").statusCode());

            assertEquals(List.of("event=access outcome=denied mechanism=BASIC user=bob remote=127.0.0.1"
                    + " uri=/admin/x reason=role"), log.warnings());
        }
    }

    @Test
    void aRequestAnExcludingConstraintRefusesIsLogged() throws Exception {
        try (var app = new SecureApp(model("BASIC")); var log = audit()) {
            assertEquals(403, app.get("/closed/x").statusCode());

            assertEquals(List.of("event=access outcome=denied mechanism=- user=- remote=127.0.0.1"
                    + " uri=/closed/x reason=excluded"), log.warnings());
        }
    }

    @Test
    void aConfidentialConstraintThatRefusesPlainHttpIsLogged() throws Exception {
        var model = WebAppModel.builder("/")
                .servlet(new ServletDecl("page", Page.class, Page::new, List.of("/conf/*"), Map.of(), -1, false))
                .securityConstraints(List.of(constraint(List.of("/conf/*"), List.of(), List.of(), null,
                        "CONFIDENTIAL")))
                .build();
        try (var app = new SecureApp(model); var log = audit()) {
            assertEquals(403, app.get("/conf/x").statusCode());

            assertEquals(List.of("event=access outcome=denied mechanism=- user=- remote=127.0.0.1"
                    + " uri=/conf/x reason=insecure-transport"), log.warnings());
        }
    }

    @Test
    void aClientCertificateLoginIsLoggedAndOneTheStoreRefusesToo() throws Exception {
        IdentityStore store = InMemoryIdentityStore.builder()
                .certificateUser(TlsTestCertificates.ALICE_DN, "admin").build();
        var model = WebAppModel.builder("/")
                .servlet(new ServletDecl("page", Page.class, Page::new, List.of("/admin/*"), Map.of(), -1, false))
                .securityConstraints(List.of(constraint(List.of("/admin/*"), List.of(), List.of(), List.of("admin"),
                        "CONFIDENTIAL")))
                .loginConfig(new LoginConfigDef("CLIENT-CERT", null, null, null))
                .build();
        var certs = TlsTestCertificates.get();
        var settings = SecuritySettings.DEFAULTS.withIdentityStore(store);
        try (var log = audit()) {
            try (var alice = new SecureApp(model, settings, certs.serverContext(), certs.clientContext("alice"),
                    HttpClient.Version.HTTP_1_1)) {
                assertEquals(200, alice.get("/admin/x").statusCode());
            }
            try (var bob = new SecureApp(model, settings, certs.serverContext(), certs.clientContext("bob"),
                    HttpClient.Version.HTTP_1_1)) {
                assertEquals(403, bob.get("/admin/x").statusCode());
            }

            assertEquals(1, log.infos().size(), log.infos().toString());
            assertTrue(log.infos().getFirst().startsWith("event=login outcome=success mechanism=CLIENT_CERT user="),
                    log.infos().getFirst());
            assertEquals(1, log.warnings().size(), log.warnings().toString());
            String refused = log.warnings().getFirst();
            assertTrue(refused.startsWith("event=login outcome=failure mechanism=CLIENT_CERT user=\"CN=Bob Example,"),
                    refused);
            assertTrue(refused.endsWith("\" remote=127.0.0.1 uri=/admin/x reason=invalid-credentials"), refused);
        }
    }
}
