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
package io.vidocq.runtime.it.foyservlet;

import io.vidocq.runtime.core.VidocqBootstrap;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Plain HTTP next to HTTPS under the assembled runtime (Vidocq/vidocq#877): a {@code CONFIDENTIAL} constraint
 * redirects to the port the HTTPS listener bound, without {@code vidocq.servlet.confidential-port}, and
 * {@code vidocq.http.insecure-requests=redirect} redirects every plain request, constraint or not. Both listeners
 * are on port {@code 0}: the port of the redirect is only known once the HTTPS listener is bound.
 *
 * <p>The key store is generated at test time with the JDK's {@code keytool}: nothing is committed.
 */
class FoyServletHttpsRedirectTest {

    private static final String PASSWORD = "it-store-secret";

    /** {@code /greeting} needs a confidential transport; {@code /ticket} does not. */
    private static final String CONFIDENTIAL_WEB_XML = """
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
              <security-constraint>
                <web-resource-collection>
                  <web-resource-name>greeting</web-resource-name>
                  <url-pattern>/greeting</url-pattern>
                </web-resource-collection>
                <user-data-constraint><transport-guarantee>CONFIDENTIAL</transport-guarantee></user-data-constraint>
              </security-constraint>
            </web-app>
            """;

    private static Path dir;

    private final List<String> keys = new ArrayList<>();
    private VidocqBootstrap bootstrap;
    private ClassLoader previousLoader;
    private URLClassLoader descriptorLoader;
    private int httpPort;
    private int httpsPort;

    @BeforeAll
    static void generate() throws Exception {
        dir = Files.createTempDirectory("vidocq-it-redirect-");
        List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
                "-dname", "CN=localhost", "-ext", "san=ip:127.0.0.1", "-storetype", "PKCS12",
                "-keystore", store().toString(), "-storepass", PASSWORD, "-keypass", PASSWORD);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        byte[] output;
        try (InputStream in = process.getInputStream()) {
            output = in.readAllBytes();
        }
        if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly();
            throw new IllegalStateException("keytool failed: " + new String(output, StandardCharsets.UTF_8));
        }
    }

    @AfterAll
    static void delete() throws IOException {
        Files.delete(store());
        Files.delete(dir);
    }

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
    void aConfidentialConstraintRedirectsToThePortTheHttpsListenerBound() throws Exception {
        boot(Map.of());

        HttpResponse<String> plain = get("http", httpPort, "/greeting?lang=fr", HttpClient.Redirect.NEVER);

        assertEquals(302, plain.statusCode(), plain.body());
        assertEquals(Optional.of("https://127.0.0.1:" + httpsPort + "/greeting?lang=fr"),
                plain.headers().firstValue("Location"));
        assertEquals(200, get("http", httpPort, "/greeting", HttpClient.Redirect.NORMAL).statusCode(),
                "a client that follows reaches the servlet over HTTPS");
        assertEquals(200, get("https", httpsPort, "/greeting", HttpClient.Redirect.NEVER).statusCode());
    }

    @Test
    void aResourceWithoutTheConstraintIsStillServedOverPlainHttp() throws Exception {
        boot(Map.of());

        HttpResponse<String> plain = get("http", httpPort, "/ticket", HttpClient.Redirect.NEVER);

        assertEquals(200, plain.statusCode(), plain.body());
        assertEquals(Optional.empty(), plain.headers().firstValue("Location"));
    }

    @Test
    void aConfiguredConfidentialPortWinsOverTheBoundOne() throws Exception {
        // The port the clients see, behind a proxy or a port mapping.
        boot(Map.of("vidocq.servlet.confidential-port", "443"));

        assertEquals(Optional.of("https://127.0.0.1/greeting"),
                get("http", httpPort, "/greeting", HttpClient.Redirect.NEVER).headers().firstValue("Location"));
    }

    @Test
    void redirectingEveryPlainRequestLeavesNothingServedOverPlainHttp() throws Exception {
        boot(Map.of("vidocq.http.insecure-requests", "redirect"));

        for (String path : List.of("/ticket", "/greeting", "/no/such/resource")) {
            HttpResponse<String> plain = get("http", httpPort, path, HttpClient.Redirect.NEVER);
            assertEquals(308, plain.statusCode(), path);
            assertEquals(Optional.of("https://127.0.0.1:" + httpsPort + path),
                    plain.headers().firstValue("Location"));
        }
        HttpResponse<String> followed = get("http", httpPort, "/greeting", HttpClient.Redirect.NORMAL);
        assertEquals(200, followed.statusCode(), followed.body());
        assertEquals("https", followed.uri().getScheme());
        assertEquals(GreetingServlet.TEXT, followed.body());
    }

    /** Boots the application on HTTP and HTTPS, both on port 0, with {@code extra} on top. */
    private void boot(Map<String, String> extra) throws Exception {
        Map<String, String> config = new HashMap<>(Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "0",
                "vidocq.https.port", "0",
                "vidocq.tls.key-store", store().toString(),
                "vidocq.tls.key-store-password", PASSWORD));
        config.putAll(extra);
        config.forEach((key, value) -> {
            System.setProperty(key, value);
            keys.add(key);
        });
        Path root = Files.createDirectories(dir.resolve("app-" + System.nanoTime()).resolve("WEB-INF"));
        Files.writeString(root.resolve("web.xml"), CONFIDENTIAL_WEB_XML);
        previousLoader = Thread.currentThread().getContextClassLoader();
        descriptorLoader = new URLClassLoader(new URL[]{root.getParent().toUri().toURL()}, previousLoader);
        Thread.currentThread().setContextClassLoader(descriptorLoader);
        try (BoundPort port = BoundPort.watch()) {
            bootstrap = VidocqBootstrap.create().configure().start();
            httpPort = port.port();
            httpsPort = port.port("https");
        } finally {
            Files.delete(root.resolve("web.xml"));
            Files.delete(root);
            Files.delete(root.getParent());
        }
    }

    private static HttpResponse<String> get(String scheme, int port, String target, HttpClient.Redirect redirect)
            throws Exception {
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store())) {
            trusted.load(in, PASSWORD.toCharArray());
        }
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        try (HttpClient http = HttpClient.newBuilder().sslContext(context).followRedirects(redirect)
                .connectTimeout(Duration.ofSeconds(30)).build()) {
            return http.send(HttpRequest.newBuilder(URI.create(scheme + "://127.0.0.1:" + port + target))
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static Path store() {
        return dir.resolve("server.p12");
    }
}
