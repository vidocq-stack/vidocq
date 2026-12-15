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
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * CLIENT-CERT under the assembled runtime, over real TLS (Vidocq/vidocq#872): the HTTPS listener of
 * {@code vidocq.https.*} and {@code vidocq.tls.*} asks for a client certificate and checks it against the trusted
 * certificates, the servlet reads the chain from {@code jakarta.servlet.request.X509Certificate}, and the
 * application's {@link AccountStore} authenticates its subject, with its roles. The configured certificate users,
 * {@code vidocq.servlet.users.<name>.subject-dn}, are the other user base: an application with a store bean cannot
 * have them, and the runtime's Servlet TCK runner authenticates the TCK's client through them.
 *
 * <p>The key stores are generated at test time with the JDK's {@code keytool}: nothing is committed.
 */
class FoyServletClientCertTest {

    private static final String PASSWORD = "it-store-secret";
    private static final String PARTNER_DN = AccountStore.PARTNER_DN;
    private static final String STRANGER_DN = "CN=stranger, O=Vidocq IT";

    private static final String CLIENT_CERT_WEB_XML = """
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
              <login-config><auth-method>CLIENT-CERT</auth-method></login-config>
            </web-app>
            """;

    private static Path dir;

    private final List<String> keys = new ArrayList<>();
    private VidocqBootstrap bootstrap;
    private ClassLoader previousLoader;
    private URLClassLoader descriptorLoader;

    @BeforeAll
    static void generate() throws Exception {
        dir = Files.createTempDirectory("vidocq-it-tls-");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=localhost", "-ext", "san=ip:127.0.0.1", "-storetype", "PKCS12",
                "-keystore", store("server").toString(), "-storepass", PASSWORD, "-keypass", PASSWORD);
        for (String client : List.of("partner", "stranger")) {
            keytool("-genkeypair", "-alias", client, "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
                    "-dname", client.equals("partner") ? PARTNER_DN : STRANGER_DN, "-storetype", "PKCS12",
                    "-keystore", store(client).toString(), "-storepass", PASSWORD, "-keypass", PASSWORD);
            keytool("-exportcert", "-rfc", "-alias", client, "-keystore", store(client).toString(),
                    "-storepass", PASSWORD, "-file", dir.resolve(client + ".crt").toString());
        }
    }

    @AfterAll
    static void delete() throws IOException {
        try (var files = Files.list(dir)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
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
    void aTrustedCertificateOfAKnownSubjectIsAuthenticatedWithItsRoles() throws Exception {
        int port = boot(dir.resolve("partner.crt") + "," + dir.resolve("stranger.crt"));

        HttpResponse<String> r = get(port, "partner");

        assertEquals(200, r.statusCode(), r.body());
        assertEquals("https|true|CLIENT_CERT|partner|CN=partner,O=Vidocq IT", r.body());
    }

    @Test
    void aTrustedCertificateOfAnotherSubjectIsRefused() throws Exception {
        int port = boot(dir.resolve("partner.crt") + "," + dir.resolve("stranger.crt"));

        // Foy refuses a certificate its store does not know with 403: the client cannot offer another one.
        assertEquals(403, get(port, "stranger").statusCode());
    }

    @Test
    void anUntrustedCertificateFailsTheHandshake() throws Exception {
        int port = boot(dir.resolve("partner.crt").toString());

        assertThrows(IOException.class, () -> get(port, "stranger"));
    }

    /** Boots the application on HTTPS only, trusting the certificates of {@code trusted}; returns its port. */
    private int boot(String trusted) throws Exception {
        set(Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "0",
                "vidocq.http.insecure-requests", "disabled",
                "vidocq.https.port", "0",
                "vidocq.tls.key-store", store("server").toString(),
                "vidocq.tls.key-store-password", PASSWORD,
                "vidocq.tls.client-auth", "required",
                "vidocq.tls.trust-cert", trusted));
        Path root = Files.createDirectories(dir.resolve("app-" + System.nanoTime()).resolve("WEB-INF"));
        Files.writeString(root.resolve("web.xml"), CLIENT_CERT_WEB_XML);
        previousLoader = Thread.currentThread().getContextClassLoader();
        descriptorLoader = new URLClassLoader(new URL[]{root.getParent().toUri().toURL()}, previousLoader);
        Thread.currentThread().setContextClassLoader(descriptorLoader);
        try (BoundPort port = BoundPort.watch()) {
            bootstrap = VidocqBootstrap.create().configure().start();
            return port.port("https");
        } finally {
            Files.delete(root.resolve("web.xml"));
            Files.delete(root);
            Files.delete(root.getParent());
        }
    }

    private void set(Map<String, String> values) {
        values.forEach((key, value) -> {
            System.setProperty(key, value);
            keys.add(key);
        });
    }

    private static HttpResponse<String> get(int port, String client) throws Exception {
        try (HttpClient http = HttpClient.newBuilder().sslContext(clientContext(client))
                .connectTimeout(Duration.ofSeconds(30)).build()) {
            return http.send(HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/partner"))
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** Presents the certificate of {@code client}, trusts the server's. */
    private static SSLContext clientContext(String client) throws GeneralSecurityException, IOException {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(load(store(client)), PASSWORD.toCharArray());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(load(store("server")));
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return context;
    }

    private static KeyStore load(Path file) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            store.load(in, PASSWORD.toCharArray());
        }
        return store;
    }

    private static Path store(String name) {
        return dir.resolve(name + ".p12");
    }

    private static void keytool(String... arguments) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        command.addAll(List.of(arguments));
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
}
