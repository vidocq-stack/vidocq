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
package io.vidocq.jakartaee.foy.internal.container;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.jakartaee.foy.internal.boot.DeployOptions;
import io.vidocq.jakartaee.foy.internal.boot.Deployment;
import io.vidocq.jakartaee.foy.internal.boot.WebAppDeployer;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel.ServletDecl;
import io.vidocq.jakartaee.foy.internal.bridge.ChappeServletBridge;
import io.vidocq.jakartaee.foy.internal.security.InMemoryIdentityStore;
import io.vidocq.jakartaee.foy.internal.security.SecuritySettings;
import io.vidocq.jakartaee.foy.spi.security.AccessControl;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.LoginConfigDef;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.SecurityConstraintDef;
import io.vidocq.jakartaee.foy.internal.webxml.SecurityDefs.WebResourceCollectionDef;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ChappeServletBridge#serves}: whether the application has something for a request, asked by a
 * transport that puts several handlers on one prefix (vidocq#802). A request only the container default
 * servlet would take, for a file that does not exist, is not the application's: it goes to the next
 * handler instead of answering 404.
 */
class ServesRequestTest {

    @TempDir Path root;
    private Deployment deployment;

    @BeforeEach
    void files() throws IOException {
        Files.createDirectories(root.resolve("docs"));
        Files.writeString(root.resolve("docs/index.html"), "INDEX");
        Files.writeString(root.resolve("plain.txt"), "plain");
    }

    @AfterEach
    void tearDown() {
        if (deployment != null) deployment.close();
    }

    private ChappeServletBridge deploy(ServletDecl... servlets) {
        var b = WebAppModel.builder("/ctx").welcomeFiles(List.of("index.html"));
        for (var s : servlets) b.servlet(s);
        deployment = WebAppDeployer.deploy(b.build(), DeployOptions.defaults(getClass().getClassLoader())
                .withResourceProvider(new WelcomeFilesTest.Provider(root)));
        return (ChappeServletBridge) deployment.handler();
    }

    private static ServletDecl who(String name, String... patterns) {
        return new ServletDecl(name, WelcomeFilesTest.Who.class, WelcomeFilesTest.Who::new, List.of(patterns),
                Map.of(), -1, true);
    }

    @Test
    void aMappedServletAFileAWelcomeFileAndADirectoryRedirectAreServed() {
        ChappeServletBridge bridge = deploy(who("cart", "/cart"));

        assertTrue(bridge.serves(request("/ctx/cart")));
        assertTrue(bridge.serves(request("/ctx/plain.txt")));
        assertTrue(bridge.serves(request("/ctx/docs/")));
        assertTrue(bridge.serves(request("/ctx/docs")));
    }

    @Test
    void aPathOnlyTheContainerDefaultServletWouldTakeIsNotServed() {
        ChappeServletBridge bridge = deploy(who("cart", "/cart"));

        assertFalse(bridge.serves(request("/ctx/items")));
        assertFalse(bridge.serves(request("/ctx/missing.txt")));
        assertFalse(bridge.serves(request("/ctx/")));
        assertFalse(bridge.serves(request("/elsewhere")));
        assertFalse(bridge.serves(request("/ctx/WEB-INF/web.xml")));
    }

    @Test
    void anApplicationDefaultServletServesEveryPath() {
        ChappeServletBridge bridge = deploy(who("all", "/"));

        assertTrue(bridge.serves(request("/ctx/items")));
    }

    /**
     * A path under a security constraint is the application's whether a resource exists there or
     * not: the bridge denies it the same way, so an anonymous client cannot tell which protected
     * files exist from which handler answers (BUG-20261212-19).
     */
    @Test
    void aConstrainedPathIsServedWhetherOrNotAResourceExistsThere() throws IOException {
        Files.createDirectories(root.resolve("admin/reports"));
        Files.writeString(root.resolve("admin/secret.txt"), "secret");
        ChappeServletBridge bridge = deployConstrained(
                constraint(List.of("admin"), null, "/admin/*"), null);

        assertTrue(bridge.serves(request("/ctx/admin/secret.txt")));
        assertTrue(bridge.serves(request("/ctx/admin/missing.txt")), "a missing protected file");
        assertTrue(bridge.serves(request("/ctx/admin/reports")), "an existing protected directory");
        assertTrue(bridge.serves(request("/ctx/admin/nothing")), "a missing protected directory");
        assertFalse(bridge.serves(request("/ctx/missing.txt")), "an unconstrained path keeps its probes");
    }

    @Test
    void anExcludedOrConfidentialPathIsServedWhetherOrNotAResourceExistsThere() {
        ChappeServletBridge bridge = deployConstrained(List.of(
                constraint(List.of(), null, "/closed/*").getFirst(),
                constraint(null, "CONFIDENTIAL", "/secure/*").getFirst()), null);

        assertTrue(bridge.serves(request("/ctx/closed/missing.txt")));
        assertTrue(bridge.serves(request("/ctx/secure/missing.txt")));
    }

    @Test
    void aConstraintOnOtherMethodsLeavesTheProbesInPlace() {
        ChappeServletBridge bridge = deployConstrained(List.of(new SecurityConstraintDef(
                List.of(new WebResourceCollectionDef("writes", List.of("/admin/*"), List.of("POST"), List.of())),
                List.of("admin"), null)), null);

        assertFalse(bridge.serves(request("/ctx/admin/missing.txt")), "GET is not constrained");
        assertTrue(bridge.serves(request(HttpMethod.POST, "/ctx/admin/missing.txt")));
    }

    @Test
    void anEncodedPathOrAPathParameterIsJudgedOnTheCanonicalPath() throws IOException {
        Files.createDirectories(root.resolve("admin"));
        Files.writeString(root.resolve("admin/secret.txt"), "secret");
        ChappeServletBridge bridge = deployConstrained(constraint(List.of("admin"), null, "/admin/*"), null);

        assertTrue(bridge.serves(request("/ctx/admin/%6Dissing.txt")));
        assertTrue(bridge.serves(request("/ctx/admin/%73ecret.txt")));
        assertTrue(bridge.serves(request("/ctx/admin;x=1/missing.txt")));
        assertTrue(bridge.serves(request("/ctx/admin;x=1/secret.txt")));
    }

    @Test
    void headIsGuardedByAConstraintOnEveryMethod() {
        ChappeServletBridge bridge = deployConstrained(constraint(List.of("admin"), null, "/admin/*"), null);

        assertTrue(bridge.serves(request(HttpMethod.HEAD, "/ctx/admin/missing.txt")));
    }

    @Test
    void anOmittedMethodKeepsTheProbesAndTheOthersAreGuarded() {
        ChappeServletBridge bridge = deployConstrained(List.of(new SecurityConstraintDef(
                List.of(new WebResourceCollectionDef("not-get", List.of("/admin/*"), List.of(), List.of("GET"))),
                List.of("admin"), null)), null);

        assertFalse(bridge.serves(request("/ctx/admin/missing.txt")), "GET is omitted from the constraint");
        assertTrue(bridge.serves(request(HttpMethod.HEAD, "/ctx/admin/missing.txt")));
        assertTrue(bridge.serves(request(HttpMethod.POST, "/ctx/admin/missing.txt")));
    }

    /**
     * A directory whose welcome file is guarded is served whether or not that file exists: the
     * bridge checks the welcome file's constraint when it re-dispatches to it.
     */
    @Test
    void aDirectoryWithAGuardedWelcomeFileIsServedWhetherOrNotTheFileExists() throws IOException {
        Files.createDirectories(root.resolve("area"));
        Files.createDirectories(root.resolve("empty"));
        Files.writeString(root.resolve("area/index.html"), "AREA");
        ChappeServletBridge bridge = deployConstrained(List.of(
                constraint(List.of("admin"), null, "/area/index.html").getFirst(),
                constraint(List.of("admin"), null, "/empty/index.html").getFirst()), null);

        assertTrue(bridge.serves(request("/ctx/area/")));
        assertTrue(bridge.serves(request("/ctx/empty/")), "a missing guarded welcome file");
        assertFalse(bridge.serves(request("/ctx/other/")), "a directory without a guarded welcome file");
    }

    /**
     * The handling agrees with {@link ChappeServletBridge#serves}: a directory whose guarded welcome
     * file is missing is denied like one whose welcome file exists, and only an authorised client
     * learns that it is missing (404).
     */
    @Test
    void aMissingGuardedWelcomeFileIsDeniedLikeAnExistingOne() throws Exception {
        Files.createDirectories(root.resolve("area"));
        Files.createDirectories(root.resolve("empty"));
        Files.writeString(root.resolve("area/index.html"), "AREA");
        var users = InMemoryIdentityStore.builder()
                .user("alice", "a-secret".toCharArray(), "admin")
                .user("bob", "b-secret".toCharArray(), "user")
                .build();
        var b = WebAppModel.builder("/ctx").welcomeFiles(List.of("index.html"))
                .securityConstraints(List.of(
                        constraint(List.of("admin"), null, "/area/index.html").getFirst(),
                        constraint(List.of("admin"), null, "/empty/index.html").getFirst()))
                .securityRoles(List.of("admin"));
        deployment = WebAppDeployer.deploy(b.build(), DeployOptions.defaults(getClass().getClassLoader())
                .withResourceProvider(new WelcomeFilesTest.Provider(root)).withIdentityStore(users));
        var bridge = (ChappeServletBridge) deployment.handler();

        Response existing = bridge.handle(request("/ctx/area/"));
        Response missing = bridge.handle(request("/ctx/empty/"));
        assertEquals(401, existing.status().code());
        assertEquals(existing.status().code(), missing.status().code());
        assertEquals(existing.headers().firstOrNull("WWW-Authenticate"),
                missing.headers().firstOrNull("WWW-Authenticate"));

        assertEquals(403, bridge.handle(request(HttpMethod.GET, "/ctx/area/", "bob:b-secret")).status().code());
        assertEquals(403, bridge.handle(request(HttpMethod.GET, "/ctx/empty/", "bob:b-secret")).status().code());

        assertEquals(200, bridge.handle(request(HttpMethod.GET, "/ctx/area/", "alice:a-secret")).status().code());
        assertEquals(404, bridge.handle(request(HttpMethod.GET, "/ctx/empty/", "alice:a-secret")).status().code());
    }

    @Test
    void aWelcomeFileGuardedByAnExtensionPatternIsServedWhetherOrNotItExists() throws IOException {
        Files.createDirectories(root.resolve("empty"));
        ChappeServletBridge bridge = deployConstrained(constraint(List.of("admin"), null, "*.html"), null);

        assertTrue(bridge.serves(request("/ctx/empty/")));
        assertTrue(bridge.serves(request("/ctx/nowhere/")));
    }

    @Test
    void theFormLoginActionIsServed() {
        ChappeServletBridge bridge = deployConstrained(constraint(List.of("admin"), null, "/admin/*"),
                new LoginConfigDef("FORM", null, "/login.html", "/error.html"));

        assertTrue(bridge.serves(request(HttpMethod.POST, "/ctx/j_security_check")));
    }

    /**
     * An {@code AccessControl} policy that refuses anonymous callers a path no descriptor constraint guards
     * guards it too (BUG-20261216-01): {@code serves} asked the constraints alone, so an existing file got the
     * policy's refusal and a missing one went to the next mount, and the answer told which files exist.
     */
    @Test
    void aPathTheAccessControlRefusesToAnonymousCallersIsServedWhetherOrNotAResourceExistsThere()
            throws IOException {
        Files.createDirectories(root.resolve("vault"));
        Files.writeString(root.resolve("vault/secret.txt"), "secret");
        AccessControl control = (path, method, caller, constraints) ->
                !path.startsWith("/vault/") && constraints.permits(path, method, caller);
        ChappeServletBridge bridge = deployWith(SecuritySettings.DEFAULTS.withAccessControl(control));

        assertTrue(bridge.serves(request("/ctx/vault/secret.txt")));
        assertTrue(bridge.serves(request("/ctx/vault/missing.txt")), "a missing file the policy refuses");
        assertTrue(bridge.serves(request("/ctx/plain.txt")), "an existing open file");
        assertFalse(bridge.serves(request("/ctx/missing.txt")), "a missing open file keeps its probes");
    }

    /**
     * A policy that throws fails closed: the path is the application's, which then answers as it does. The first
     * failure is logged once, as a WARNING, not at every request.
     */
    @Test
    void aPolicyThatThrowsGuardsThePathAndIsReportedOnce() {
        AccessControl control = (path, method, caller, constraints) -> {
            throw new IllegalStateException("policy unavailable");
        };
        ChappeServletBridge bridge = deployWith(SecuritySettings.DEFAULTS.withAccessControl(control));

        try (var log = io.vidocq.jakartaee.foy.internal.LogCapture.of(
                io.vidocq.jakartaee.foy.internal.security.WebSecurity.class.getName())) {
            assertTrue(bridge.serves(request("/ctx/missing.txt")));
            assertTrue(bridge.serves(request("/ctx/other.txt")));
            List<String> warnings = log.warnings();
            assertEquals(1, warnings.size(), warnings::toString);
            assertTrue(warnings.getFirst().contains("IllegalStateException"), warnings::toString);
        }
    }

    private ChappeServletBridge deployWith(SecuritySettings security) {
        var b = WebAppModel.builder("/ctx").welcomeFiles(List.of("index.html"));
        deployment = WebAppDeployer.deploy(b.build(), DeployOptions.defaults(getClass().getClassLoader())
                .withResourceProvider(new WelcomeFilesTest.Provider(root)).withSecurity(security));
        return (ChappeServletBridge) deployment.handler();
    }

    private ChappeServletBridge deployConstrained(List<SecurityConstraintDef> constraints, LoginConfigDef login) {
        var b = WebAppModel.builder("/ctx").welcomeFiles(List.of("index.html"))
                .securityConstraints(constraints).securityRoles(List.of("admin"));
        if (login != null) b.loginConfig(login);
        deployment = WebAppDeployer.deploy(b.build(), DeployOptions.defaults(getClass().getClassLoader())
                .withResourceProvider(new WelcomeFilesTest.Provider(root)));
        return (ChappeServletBridge) deployment.handler();
    }

    private static List<SecurityConstraintDef> constraint(List<String> roles, String guarantee, String pattern) {
        return List.of(new SecurityConstraintDef(
                List.of(new WebResourceCollectionDef("area", List.of(pattern), List.of(), List.of())),
                roles, guarantee));
    }

    private static Request request(String path) {
        return request(HttpMethod.GET, path);
    }

    private static Request request(HttpMethod method, String path) {
        return request(method, path, null);
    }

    private static Request request(HttpMethod method, String path, String userPass) {
        Headers headers = userPass == null ? Headers.empty() : Headers.of("Authorization",
                "Basic " + Base64.getEncoder().encodeToString(userPass.getBytes(StandardCharsets.UTF_8)));
        return new Request() {
            @Override public HttpMethod method() { return method; }
            @Override public URI uri() { return URI.create(path); }
            @Override public String path() { return path; }
            @Override public String query() { return null; }
            @Override public HttpVersion version() { return HttpVersion.HTTP_1_1; }
            @Override public Headers headers() { return headers; }
            @Override public Body body() { return Body.empty(); }
            @Override public Map<String, String> pathParams() { return Map.of(); }
            @Override public Map<String, String> queryParams() { return Map.of(); }
        };
    }
}
