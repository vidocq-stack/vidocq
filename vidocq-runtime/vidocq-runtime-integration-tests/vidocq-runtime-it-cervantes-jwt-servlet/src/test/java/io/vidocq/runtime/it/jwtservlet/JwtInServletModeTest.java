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
package io.vidocq.runtime.it.jwtservlet;

import io.vidocq.runtime.core.VidocqBootstrap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * MicroProfile JWT holds when the REST resources are a Servlet of the Foy deployment, which {@code vidocq.rest.mode}
 * resolves to with Foy and cassini-servlet there. No security constraint of the deployment covers the resource: only
 * the Cervantes filters, which the Servlet's stack gets from the CDI container, check the token and the roles. Under
 * an {@code Application} that lists nothing, and under one that lists its resource, which keeps every provider bean
 * (BUG-20261214-20). vidocq-security-scans#100 feared that this mode served {@code @RolesAllowed} methods unchecked.
 */
class JwtInServletModeTest {

    private static final String ISSUER = "https://issuer.vidocq.dev";
    private static final String EMPTY_WEB_XML = """
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1"/>
            """;

    private static final List<String> KEYS = new ArrayList<>();
    private static KeyPair keys;
    private static VidocqBootstrap bootstrap;
    private static ClassLoader previousLoader;
    private static URLClassLoader descriptorLoader;
    private static int port;

    @BeforeAll
    static void boot() throws Exception {
        keys = TestJwt.rsaKeyPair();
        Map<String, String> config = Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "0",
                "mp.jwt.verify.publickey", TestJwt.publicKeyBase64(keys.getPublic()),
                "mp.jwt.verify.issuer", ISSUER);
        config.forEach((key, value) -> {
            System.setProperty(key, value);
            KEYS.add(key);
        });
        Path dir = Files.createTempDirectory("vidocq-it-jwt-servlet-");
        Path webInf = Files.createDirectories(dir.resolve("WEB-INF"));
        Files.writeString(webInf.resolve("web.xml"), EMPTY_WEB_XML);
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

    @AfterAll
    static void shutdown() throws Exception {
        if (bootstrap != null) bootstrap.shutdown();
        if (descriptorLoader != null) {
            Thread.currentThread().setContextClassLoader(previousLoader);
            descriptorLoader.close();
        }
        KEYS.forEach(System::clearProperty);
    }

    @ParameterizedTest(name = "/{0}")
    @ValueSource(strings = {"all", "listed"})
    void aRolesAllowedMethodWantsAToken(String application) throws Exception {
        HttpResponse<String> response = get("/" + application + "/secured/admin", null);

        assertEquals(401, response.statusCode(), response.body());
    }

    @ParameterizedTest(name = "/{0}")
    @ValueSource(strings = {"all", "listed"})
    void aRolesAllowedMethodWantsTheRole(String application) throws Exception {
        String token = TestJwt.signRs256(keys.getPrivate(), ISSUER, "alice", List.of("user"));

        HttpResponse<String> response = get("/" + application + "/secured/admin", token);

        assertEquals(403, response.statusCode(), response.body());
    }

    @ParameterizedTest(name = "/{0}")
    @ValueSource(strings = {"all", "listed"})
    void aTokenWithTheRoleIsServedAsItsCaller(String application) throws Exception {
        String token = TestJwt.signRs256(keys.getPrivate(), ISSUER, "bob", List.of("admin"));

        HttpResponse<String> response = get("/" + application + "/secured/admin", token);

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("admin for bob", response.body());
    }

    @ParameterizedTest(name = "/{0}")
    @ValueSource(strings = {"all", "listed"})
    void aPermitAllMethodWantsNoToken(String application) throws Exception {
        HttpResponse<String> response = get("/" + application + "/secured/open", null);

        assertEquals(200, response.statusCode(), response.body());
    }

    /** A GET with the bearer {@code token}, or anonymous when it is null. */
    private static HttpResponse<String> get(String target, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target))
                .timeout(Duration.ofSeconds(5)).GET();
        if (token != null) request.header("Authorization", "Bearer " + token);
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
