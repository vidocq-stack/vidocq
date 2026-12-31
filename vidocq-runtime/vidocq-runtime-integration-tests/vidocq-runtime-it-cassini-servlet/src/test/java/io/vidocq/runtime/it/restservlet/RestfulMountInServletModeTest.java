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
package io.vidocq.runtime.it.restservlet;

import io.vidocq.runtime.core.VidocqBootstrap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.CookieManager;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A declarative {@code restful} mount when the REST resources are a Servlet of the Foy deployment
 * ({@code vidocq.rest.mode} resolves to {@code servlet}: Foy and {@code cassini-servlet} are both there), with a
 * {@code web.xml} constraint that reserves {@code /api/*} to the {@code admin} role (BUG-20261210-121).
 *
 * <p>Chappe asks the longest prefix first, and on a shared prefix the restful mount before the servlets: a mount on
 * {@code /api} answered the protected resource itself, without Foy's filters, constraints or caller. The start now
 * stops on such a mount, names its resources and the ways out; a mount of the platform's operations endpoints only,
 * MicroProfile Health here, still starts, and an explicit opt-in keeps a mount of the application's resources.</p>
 */
class RestfulMountInServletModeTest {

    /** {@code /api/*} is reserved to the {@code admin} role, over BASIC. */
    private static final String PROTECTED_API_WEB_XML = """
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
              <security-constraint>
                <web-resource-collection>
                  <web-resource-name>api</web-resource-name>
                  <url-pattern>/api/*</url-pattern>
                </web-resource-collection>
                <auth-constraint><role-name>admin</role-name></auth-constraint>
              </security-constraint>
              <login-config><auth-method>BASIC</auth-method></login-config>
              <security-role><role-name>admin</role-name></security-role>
            </web-app>
            """;

    private static final Map<String, String> API_MOUNT = Map.of(
            "vidocq.http.mount.api.type", "restful",
            "vidocq.http.mount.api.path", "/api");

    private static final Map<String, String> HEALTH_MOUNT = Map.of(
            "vidocq.http.mount.health.type", "restful",
            "vidocq.http.mount.health.path", "/health",
            "vidocq.http.mount.health.strip-prefix", "false",
            "vidocq.http.mount.health.include-packages", "io.vidocq.microprofile.knock");

    private static final String ALICE = "alice";

    private final CookieManager cookies = new CookieManager();
    private final List<String> keys = new ArrayList<>();
    private VidocqBootstrap bootstrap;
    private ClassLoader previousLoader;
    private URLClassLoader descriptorLoader;
    private int port;

    @AfterEach
    void shutdown() throws Exception {
        if (bootstrap != null) bootstrap.shutdown();
        if (descriptorLoader != null) {
            Thread.currentThread().setContextClassLoader(previousLoader);
            descriptorLoader.close();
        }
        keys.forEach(System::clearProperty);
    }

    @Test
    void withoutAMountTheResourcesAreBehindTheConstraintsOfFoy() throws Exception {
        boot(Map.of());

        assertEquals(401, get("/api/items", null).statusCode());
        HttpResponse<String> admin = get("/api/items", ALICE);
        assertEquals(200, admin.statusCode(), admin.body());
        assertEquals("items for alice", admin.body());
    }

    @Test
    void aRestfulMountOfTheApplicationsResourcesStopsTheStart() {
        RuntimeException refused = assertThrows(RuntimeException.class, () -> boot(API_MOUNT));

        String message = messages(refused);
        assertTrue(message.contains("Mount 'api'"), message);
        assertTrue(message.contains(ItemsResource.class.getName()), message);
        assertTrue(message.contains("vidocq.rest.mode=chappe"), message);
        assertTrue(message.contains("vidocq.http.mount.api.outside-servlet-security=true"), message);
    }

    @Test
    void aMountScopedToThePackageOfTheApplicationStopsTheStartToo() {
        Map<String, String> scoped = new HashMap<>(API_MOUNT);
        scoped.put("vidocq.http.mount.api.include-packages", ItemsResource.class.getPackageName());

        RuntimeException refused = assertThrows(RuntimeException.class, () -> boot(scoped));

        assertTrue(messages(refused).contains(ItemsResource.class.getName()), messages(refused));
    }

    @Test
    void aMountOfTheOperationsEndpointsOnlyStartsAndAnswers() throws Exception {
        boot(HEALTH_MOUNT);

        HttpResponse<String> health = get("/health", null);
        assertEquals(200, health.statusCode(), health.body());
        assertTrue(health.body().contains("\"UP\""), health.body());
        assertEquals(401, get("/api/items", null).statusCode(), "the resources stay behind Foy");
    }

    @Test
    void theOptInOfAMountServesItsResourcesOutsideTheSecurityOfFoy() throws Exception {
        Map<String, String> optedIn = new HashMap<>(API_MOUNT);
        optedIn.put("vidocq.http.mount.api.outside-servlet-security", "true");

        boot(optedIn);

        HttpResponse<String> anonymous = get("/api/items", null);
        assertEquals(200, anonymous.statusCode(), anonymous.body());
        assertEquals("items for anonymous", anonymous.body(), "what the opt-in accepts: Foy is not asked");
    }

    @Test
    void theChappeModeKeepsTheMount() throws Exception {
        Map<String, String> chappe = new HashMap<>(API_MOUNT);
        chappe.put("vidocq.rest.mode", "chappe");

        boot(chappe);

        assertEquals("items for anonymous", get("/api/items", null).body());
    }

    /** Vidocq/vidocq#1174: a Foy filter on the REST path wraps the REST call, and can answer in its place. */
    @Test
    void aFilterOfFoyAppliesToARestCall() throws Exception {
        boot(Map.of());

        HttpResponse<String> filtered = get("/api/items", ALICE);
        assertEquals(200, filtered.statusCode(), filtered.body());
        assertEquals("items for alice", filtered.body());
        assertEquals("before", filtered.headers().firstValue(RestPathFilter.MARK).orElse("not filtered"));

        HttpResponse<String> blocked = send(request("/api/items", ALICE).header(RestPathFilter.BLOCK, "yes").GET());
        assertEquals(409, blocked.statusCode(), "the filter answers, the resource is not called");
    }

    /** The counterpart: with the resources on a Chappe mount, Foy's filter is not on their way. */
    @Test
    void inChappeModeTheFilterOfFoyIsNotAsked() throws Exception {
        Map<String, String> chappe = new HashMap<>(API_MOUNT);
        chappe.put("vidocq.rest.mode", "chappe");

        boot(chappe);

        assertTrue(get("/api/items", null).headers().firstValue(RestPathFilter.MARK).isEmpty());
    }

    /** Vidocq/vidocq#1174: one {@code @SessionScoped} bean, whichever side writes it, and one per session. */
    @Test
    void aServletAndAResourceShareTheSessionScopedBean() throws Exception {
        boot(Map.of());

        assertEquals(204, post("/basket?item=servlet", ALICE).statusCode());
        assertEquals("servlet", get("/api/basket", ALICE).body(), "written by the servlet, read by the resource");
        assertEquals(204, post("/api/basket?item=rest", ALICE).statusCode());
        assertEquals("servlet,rest", get("/basket", ALICE).body(), "written by the resource, read by the servlet");

        cookies.getCookieStore().removeAll();
        assertEquals("", get("/api/basket", ALICE).body(), "another session has a basket of its own");
    }

    /** The messages of {@code failure} and of its causes, one per line. */
    private static String messages(Throwable failure) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            all.append(t.getMessage()).append('\n');
        }
        return all.toString();
    }

    /**
     * Boots the application on plain HTTP, port 0, with the {@code web.xml} that protects {@code /api/*}, the user
     * {@code alice} of the {@code admin} role and {@code extra} on top.
     */
    private void boot(Map<String, String> extra) throws Exception {
        Map<String, String> config = new HashMap<>(Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "0",
                "vidocq.servlet.users.alice.password", "secret",
                "vidocq.servlet.users.alice.roles", "admin"));
        config.putAll(extra);
        config.forEach((key, value) -> {
            System.setProperty(key, value);
            keys.add(key);
        });
        Path dir = Files.createTempDirectory("vidocq-it-rest-servlet-");
        Path webInf = Files.createDirectories(dir.resolve("WEB-INF"));
        Files.writeString(webInf.resolve("web.xml"), PROTECTED_API_WEB_XML);
        previousLoader = Thread.currentThread().getContextClassLoader();
        descriptorLoader = new URLClassLoader(new URL[]{dir.toUri().toURL()}, previousLoader);
        Thread.currentThread().setContextClassLoader(descriptorLoader);
        try (BoundPort bound = BoundPort.watch()) {
            bootstrap = VidocqBootstrap.create().configure().start();
            port = bound.port();
        } finally {
            Files.delete(webInf.resolve("web.xml"));
            Files.delete(webInf);
            Files.delete(dir);
        }
    }

    /** A GET, as {@code user} (password {@code secret}) over BASIC, or anonymous when {@code user} is null. */
    private HttpResponse<String> get(String target, String user) throws Exception {
        return send(request(target, user).GET());
    }

    /** A POST without a body, as {@code user}. */
    private HttpResponse<String> post(String target, String user) throws Exception {
        return send(request(target, user).POST(HttpRequest.BodyPublishers.noBody()));
    }

    private HttpRequest.Builder request(String target, String user) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target))
                .timeout(Duration.ofSeconds(5));
        if (user != null) {
            request.header("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8)));
        }
        return request;
    }

    /** Sends {@code request} with the cookies of the test, which keep its session. */
    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .cookieHandler(cookies).build()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
