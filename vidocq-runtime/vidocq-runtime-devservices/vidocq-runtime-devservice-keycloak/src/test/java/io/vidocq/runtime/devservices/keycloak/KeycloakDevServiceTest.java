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
package io.vidocq.runtime.devservices.keycloak;

import io.vidocq.runtime.devservices.spi.DevServiceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import com.github.dockerjava.api.command.CreateContainerCmd;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.core.CreateContainerCmdModifier;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class KeycloakDevServiceTest {

    /** What Testcontainers gives as the Docker host when the daemon answers a socket of this machine. */
    private static final String LOCAL_DAEMON = "localhost";

    /** A bootstrap administrator password, for the containers these tests build without starting. */
    private static final String CREDENTIAL = "test-password";

    @Test
    void appliesWhenNoIssuerIsConfigured() {
        assertTrue(new KeycloakDevService().appliesWhen(ctx(Map.of())));
    }

    @Test
    void optsOutWhenIssuerIsAlreadyConfigured() {
        DevServiceContext ctx = ctx(Map.of("mp.jwt.verify.issuer", "https://kc.example/realms/app"));
        assertFalse(new KeycloakDevService().appliesWhen(ctx));
    }

    @Test
    @Timeout(300)
    void startsKeycloakAndPublishesIssuerJwksAndAppMappings() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker not available — skipping");

        KeycloakDevService svc = new KeycloakDevService();
        // No realm import -> Keycloak's built-in 'master' realm. Exercise the app-mapping helpers.
        DevServiceContext ctx = ctx(Map.of(
                "vidocq.dev.keycloak.issuer-keys", "arago.oidc.issuer",
                "vidocq.dev.keycloak.public-url-key", "arago.public.url",
                "vidocq.dev.public-url", "http://localhost:9999"));
        try (HttpClient client = HttpClient.newHttpClient()) {
            Map<String, String> props = svc.start(ctx);

            String issuer = props.get("mp.jwt.verify.issuer");
            assertTrue(issuer != null && issuer.endsWith("/realms/master"), "got " + issuer);
            assertEquals(issuer + "/protocol/openid-connect/certs",
                    props.get("mp.jwt.verify.publickey.location"));
            // App mappings: issuer fanned out + public URL injected.
            assertEquals(issuer, props.get("arago.oidc.issuer"));
            assertEquals("http://localhost:9999", props.get("arago.public.url"));
            // The developer's coordinates, for the connection-information file (BUG-20261030-16).
            assertEquals(issuer, props.get("vidocq.dev.keycloak.issuer"));
            assertEquals(issuer + "/protocol/openid-connect/token", props.get("vidocq.dev.keycloak.token-url"));
            assertEquals(issuer.substring(0, issuer.indexOf("/realms/")) + "/admin",
                    props.get("vidocq.dev.keycloak.admin-console"));
            assertEquals("admin", props.get("vidocq.dev.keycloak.admin-user"));
            String password = props.get("vidocq.dev.keycloak.admin-password");
            assertNotNull(password);
            assertNotEquals("admin", password);
            // The startup report and the dev console show the token endpoint and the admin console with its login,
            // and where the password is, never the password (BUG-20261219-41).
            Map<String, String> endpoints = svc.describe(props).endpoints();
            assertEquals(issuer + "/protocol/openid-connect/token", endpoints.get("token"));
            assertTrue(endpoints.get("admin").endsWith("/admin"), endpoints.toString());
            assertEquals(KeycloakDevService.ADMIN_LOGIN, endpoints.get("admin login"));
            assertTrue(endpoints.values().stream().noneMatch(value -> value.contains(password)), endpoints.toString());

            // Prove the issuer is live: its realm endpoint answers 200 and exposes the realm's public
            // key. (The ephemeral master realm guards the deeper OIDC endpoints — discovery/certs — with
            // a 403; an imported realm, as Arago uses, does not. The issuer root is public either way and
            // is exactly what the container's wait strategy already validated.)
            HttpResponse<String> realmInfo = client.send(
                    HttpRequest.newBuilder(URI.create(issuer))
                            .timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, realmInfo.statusCode());
            assertTrue(realmInfo.body().contains("public_key"), "realm info: " + realmInfo.body());
        } finally {
            svc.stop();
        }
    }

    /** {@code vidocq.dev.keycloak.port} pins the host port, so the issuer stays the same across starts (BUG-20261030-16). */
    @Test
    void thePortKeyPinsTheHostPort() {
        GenericContainer<?> c = KeycloakDevService.container(ctx(Map.of("vidocq.dev.keycloak.port", "8180")),
                "quay.io/keycloak/keycloak:26.0", Optional.empty(), "master", CREDENTIAL, false, LOCAL_DAEMON);

        assertEquals(List.of("127.0.0.1:8180:8080/tcp"), c.getPortBindings());
    }

    /** The administration console answers this machine only, unless the developer opens it (BUG-20261219-41). */
    @Test
    void theConsoleIsPublishedOnTheLoopbackUnlessAnotherInterfaceIsChosen() {
        GenericContainer<?> c = KeycloakDevService.container(ctx(Map.of()), "quay.io/keycloak/keycloak:26.0",
                Optional.empty(), "master", CREDENTIAL, false, LOCAL_DAEMON);
        GenericContainer<?> open = KeycloakDevService.container(ctx(Map.of("vidocq.dev.devServicesHost", "0.0.0.0",
                "vidocq.dev.keycloak.port", "8180")), "quay.io/keycloak/keycloak:26.0", Optional.empty(), "master",
                CREDENTIAL, false, LOCAL_DAEMON);

        assertEquals(List.of("127.0.0.1:8080/tcp"), c.getPortBindings());
        assertEquals(List.of(8080), c.getExposedPorts());
        assertEquals(List.of("0.0.0.0:8180:8080/tcp"), open.getPortBindings());
    }

    /** No administrator password anybody can read in this source file (BUG-20261219-41). */
    @Test
    void theBootstrapAdministratorHasAPasswordOfItsOwn() {
        String one = KeycloakDevService.adminPassword(ctx(Map.of()));
        String other = KeycloakDevService.adminPassword(ctx(Map.of()));

        assertNotEquals("admin", one);
        assertNotEquals(one, other, "a new one for each container");
        assertTrue(one.matches("[A-Za-z0-9_-]{22,}"), one);
        assertEquals("s3cret", KeycloakDevService.adminPassword(ctx(Map.of(
                "vidocq.dev.keycloak.admin-password", "s3cret"))), "the developer's own");

        GenericContainer<?> c = KeycloakDevService.container(ctx(Map.of()), "kc:26", Optional.empty(), "master",
                one, false, LOCAL_DAEMON);
        assertEquals("admin", c.getEnvMap().get("KC_BOOTSTRAP_ADMIN_USERNAME"));
        assertEquals(one, c.getEnvMap().get("KC_BOOTSTRAP_ADMIN_PASSWORD"));
    }

    /**
     * A reused container outlives the session, so it keeps the password it was created with: only one the developer
     * gives can be known again by the next session, and a new password makes a new container.
     */
    @Test
    void onlyAContainerWithTheDevelopersPasswordIsReused() {
        assertFalse(KeycloakDevService.reuse(ctx(Map.of())));
        assertFalse(KeycloakDevService.reuse(ctx(Map.of("vidocq.dev.reuse", "true"))));
        assertTrue(KeycloakDevService.reuse(ctx(Map.of("vidocq.dev.reuse", "true",
                "vidocq.dev.keycloak.admin-password", "s3cret"))));

        DevServiceContext ctx = ctx(Map.of());
        String name = createdName(KeycloakDevService.container(ctx, "kc:26", Optional.empty(), "master", "a", true,
                LOCAL_DAEMON));
        assertEquals(name, createdName(KeycloakDevService.container(ctx, "kc:26", Optional.empty(), "master", "a",
                true, LOCAL_DAEMON)));
        assertNotEquals(name, createdName(KeycloakDevService.container(ctx, "kc:26", Optional.empty(), "master", "b",
                true, LOCAL_DAEMON)));
    }

    /** The application listens where either key says, given to the launch or in its files (BUG-20261205-28). */
    @Test
    void thePublicUrlHasThePortOfTheApplication() {
        String listener = "vidocq.chappe.listener.default.port";
        String alias = "vidocq.http.port";

        assertEquals("http://localhost:8080", publicUrl(Map.of(), Map.of()));
        assertEquals("http://localhost:9090", publicUrl(Map.of(alias, "9090"), Map.of()));
        assertEquals("http://localhost:9091", publicUrl(Map.of(alias, "9090", listener, "9091"), Map.of()));
        assertEquals("http://localhost:7070", publicUrl(Map.of(), Map.of(alias, "7070")));
        assertEquals("http://localhost:7071", publicUrl(Map.of(), Map.of(alias, "7070", listener, "7071")));
        assertEquals("http://localhost:9090", publicUrl(Map.of(alias, "9090"), Map.of(listener, "7071")),
                "what the launch is given wins over the files");
        assertEquals("https://shop.example", publicUrl(Map.of("vidocq.dev.public-url", "https://shop.example",
                alias, "9090"), Map.of()));
    }

    private static String publicUrl(Map<String, String> launch, Map<String, String> files) {
        return KeycloakDevService.publicUrl(ctx(launch, files));
    }

    @Test
    void theContainerIsNamedAfterVidocqTheApplicationAndKeycloak() {
        GenericContainer<?> c = KeycloakDevService.container(ctx(Map.of()), "quay.io/keycloak/keycloak:26.0",
                Optional.empty(), "master", CREDENTIAL, false, LOCAL_DAEMON);

        assertTrue(createdName(c).matches("vidocq-dev-[a-z0-9_.-]+-keycloak-[0-9a-f]{8}"), createdName(c));
        assertEquals("true", c.getLabels().get("io.vidocq.dev"));
        assertEquals("keycloak", c.getLabels().get("io.vidocq.dev.service"));
    }

    @Test
    void aReusedContainerChangesNameWhenTheImportedRealmChanges(@TempDir Path dir) throws Exception {
        Path realm = Files.writeString(dir.resolve("realm.json"), "{\"realm\":\"vidocq\"}");
        Optional<String> realmImport = Optional.of(realm.toString());
        String name = createdName(KeycloakDevService.container(ctx(Map.of()), "kc:26", realmImport, "vidocq",
                CREDENTIAL, true, LOCAL_DAEMON));

        assertEquals(name, createdName(KeycloakDevService.container(ctx(Map.of()), "kc:26", realmImport, "vidocq",
                CREDENTIAL, true, LOCAL_DAEMON)));
        Files.writeString(realm, "{\"realm\":\"vidocq\",\"enabled\":true}");
        assertNotEquals(name, createdName(KeycloakDevService.container(ctx(Map.of()), "kc:26", realmImport, "vidocq",
                CREDENTIAL, true, LOCAL_DAEMON)));
    }

    /** The name the container's create-command modifiers give, read through a stand-in for Docker's command. */
    private static String createdName(GenericContainer<?> container) {
        String[] name = new String[1];
        CreateContainerCmd cmd = (CreateContainerCmd) Proxy.newProxyInstance(CreateContainerCmd.class.getClassLoader(),
                new Class<?>[] {CreateContainerCmd.class}, (proxy, method, args) -> {
                    if (method.getName().equals("withName")) {
                        name[0] = (String) args[0];
                    }
                    return method.getReturnType().isInstance(proxy) ? proxy : null;
                });
        for (CreateContainerCmdModifier modifier : container.getCreateContainerCmdModifiers()) {
            cmd = modifier.modify(cmd);
        }
        return name[0];
    }

    private static DevServiceContext ctx(Map<String, String> props) {
        return ctx(props, Map.of());
    }

    private static DevServiceContext ctx(Map<String, String> props, Map<String, String> files) {
        return new DevServiceContext() {
            @Override public Optional<String> applicationProperty(String key) {
                return Optional.ofNullable(files.get(key));
            }
            @Override public Optional<String> property(String key) {
                String v = props.get(key);
                return (v == null || v.isBlank()) ? Optional.empty() : Optional.of(v);
            }
            @Override public Map<String, String> properties() { return props; }
            @Override public Path basedir() { return Path.of("."); }
            @Override public Path resolve(String relative) { return Path.of(".").resolve(relative); }
            @Override public System.Logger log() { return System.getLogger("test"); }
        };
    }
}
