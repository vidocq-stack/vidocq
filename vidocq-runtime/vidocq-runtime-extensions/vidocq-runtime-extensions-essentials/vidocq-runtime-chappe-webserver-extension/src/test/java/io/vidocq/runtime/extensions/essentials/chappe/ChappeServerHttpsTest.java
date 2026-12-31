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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.TlsInfo;
import io.vidocq.runtime.spi.Suspendable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The HTTPS listener of {@code vidocq.https.*} and {@code vidocq.tls.*}, over real TLS: it serves what the
 * {@code default} listener serves, next to it or alone, negotiates HTTP/2 by ALPN, and hands a handler the
 * certificate a client presented.
 */
class ChappeServerHttpsTest {

    private static TlsFiles files;

    private ChappeServerBootstrap bootstrap;

    @BeforeAll
    static void generate() throws Exception {
        files = TlsFiles.generate();
    }

    @AfterAll
    static void delete() throws Exception {
        files.delete();
    }

    @BeforeEach
    void setUp() {
        new ChappeEngineExtension().configure(TestConfig.of(java.util.Map.of()));
        bootstrap = new ChappeServerBootstrap();
        // Who called: the subject of the client certificate, or "anonymous".
        ChappeMountPoint.instance().router(ChappeListener.DEFAULT).get("/who", ChappeServerHttpsTest::who);
    }

    private static Response who(Request request) {
        return Response.ok(request.tls().map(TlsInfo::peerCertificates).filter(chain -> !chain.isEmpty())
                .map(chain -> chain.getFirst().getSubjectX500Principal().getName())
                .orElse(request.tls().isPresent() ? "anonymous" : "plain"));
    }

    @AfterEach
    void tearDown() {
        bootstrap.onStop();
        ChappeMountPoint.uninstall();
    }

    @Test
    void servesTheMountsOfTheDefaultListenerOverHttpsAndHttp() throws Exception {
        try (LogRecords logs = new LogRecords(ChappeServerBootstrap.class.getName())) {
            start(pem());

            HttpResponse<String> secure = get(files.anonymousClient(), "https", "https");
            assertEquals(200, secure.statusCode());
            assertEquals("anonymous", secure.body());
            assertEquals(HttpClient.Version.HTTP_2, secure.version(), "ALPN negotiates h2");
            assertEquals("plain", get(null, "http", ChappeListener.DEFAULT).body());

            String url = "https://127.0.0.1:" + port("https") + "/";
            assertEquals(Optional.of(url), ChappeMountPoint.instance().boundUrl("https"));
            assertTrue(logs.messages(Level.INFO).contains("Chappe listener 'https' started on " + url),
                    logs.messages().toString());
        }
    }

    @Test
    void insecureRequestsDisabledServesHttpsAlone() throws Exception {
        Map<String, String> config = pem();
        config.put("vidocq.http.insecure-requests", "disabled");
        start(config);

        assertEquals(List.of("https"), List.copyOf(bootstrap.boundAddresses().keySet()));
        assertEquals("anonymous", get(files.anonymousClient(), "https", "https").body());
        assertEquals(Optional.empty(), ChappeMountPoint.instance().boundUrl(ChappeListener.DEFAULT));
    }

    @Test
    void aRequiredClientCertificateReachesTheHandler() throws Exception {
        Map<String, String> config = pem();
        config.put("vidocq.tls.client-auth", "required");
        config.put("vidocq.tls.trust-cert", files.clientCert.toString());
        start(config);

        assertEquals(TlsFiles.CLIENT_DN.replace(", ", ","), get(files.certifiedClient(), "https", "https").body());
        SSLContext anonymous = files.anonymousClient();
        assertThrows(IOException.class, () -> get(anonymous, "https", "https"),
                "a client without a certificate fails the handshake");
    }

    @Test
    void aRequestedClientCertificateIsOptional() throws Exception {
        Map<String, String> config = pem();
        config.put("vidocq.tls.client-auth", "request");
        config.put("vidocq.tls.trust-cert", files.clientCert.toString());
        start(config);

        assertEquals("anonymous", get(files.anonymousClient(), "https", "https").body());
        assertEquals(TlsFiles.CLIENT_DN.replace(", ", ","), get(files.certifiedClient(), "https", "https").body());
    }

    @Test
    void aKeyStoreServesLikePemFiles() throws Exception {
        Map<String, String> config = new HashMap<>(ports());
        config.put("vidocq.tls.key-store", files.serverStore.toString());
        config.put("vidocq.tls.key-store-password", TlsFiles.PASSWORD);
        start(config);

        assertEquals("anonymous", get(files.anonymousClient(), "https", "https").body());
    }

    @Test
    void aConfiguredListenerNamedHttpsConflictsWithTheHttpsListener() {
        Map<String, String> config = pem();
        config.put("vidocq.chappe.listeners", "default,https");
        config.put("vidocq.chappe.listener.https.port", "0");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> start(config));
        assertTrue(e.getMessage().contains("vidocq.tls"), e.getMessage());
    }

    @Test
    void theHttpsListenerServesAgainAfterAResume() throws Exception {
        start(pem());
        Suspendable suspendable = bootstrap;

        suspendable.suspend();
        suspendable.resume();

        assertEquals("anonymous", get(files.anonymousClient(), "https", "https").body());
        assertTrue(ChappeMountPoint.instance().boundUrl("https").orElseThrow().startsWith("https://"));
    }

    @Test
    void theStartupReportDeclaresTheHttpsListener() {
        start(pem());

        ChappeListenersSectionTest.Recorded section = new ChappeListenersSectionTest.Recorded();
        new ChappeEngineExtension().contribute(ChappeListenersSectionTest.detailed(), section);

        assertEquals(List.of(ChappeListener.DEFAULT, "https"), List.copyOf(section.listeners.keySet()));
        assertEquals("https://127.0.0.1:" + port("https") + "/", section.listeners.get("https"));
    }

    @Test
    void aNamedListenerSpeaksTlsWithItsOwnKeyMaterial() throws Exception {
        ChappeMountPoint.instance().router("admin").get("/who", ChappeServerHttpsTest::who);
        try (LogRecords logs = new LogRecords(ChappeServerBootstrap.class.getName())) {
            start(admin());

            assertEquals("anonymous", get(files.anonymousClient(), "https", "admin").body());
            assertEquals("plain", get(null, "http", ChappeListener.DEFAULT).body());
            assertFalse(bootstrap.boundAddresses().containsKey("https"), "no key material in vidocq.tls.*");

            String url = "https://127.0.0.1:" + port("admin") + "/";
            assertEquals(Optional.of(url), ChappeMountPoint.instance().boundUrl("admin"));
            assertTrue(logs.messages(Level.INFO).contains("Chappe listener 'admin' started on " + url),
                    logs.messages().toString());
        }
    }

    @Test
    void aNamedListenerAsksForAClientCertificateOnItsOwn() throws Exception {
        ChappeMountPoint.instance().router("admin").get("/who", ChappeServerHttpsTest::who);
        Map<String, String> config = admin();
        config.putAll(pem());
        config.put("vidocq.chappe.listener.admin.tls.client-auth", "required");
        config.put("vidocq.chappe.listener.admin.tls.trust-cert", files.clientCert.toString());
        start(config);

        assertEquals(TlsFiles.CLIENT_DN.replace(", ", ","), get(files.certifiedClient(), "https", "admin").body());
        SSLContext anonymous = files.anonymousClient();
        assertThrows(IOException.class, () -> get(anonymous, "https", "admin"),
                "the admin listener requires a certificate");
        assertEquals("anonymous", get(anonymous, "https", "https").body(), "the https listener asks for none");
    }

    @Test
    void aNamedTlsListenerServesAgainAfterAResume() throws Exception {
        ChappeMountPoint.instance().router("admin").get("/who", ChappeServerHttpsTest::who);
        start(admin());
        Suspendable suspendable = bootstrap;

        suspendable.suspend();
        suspendable.resume();

        assertEquals("anonymous", get(files.anonymousClient(), "https", "admin").body());
    }

    @Test
    void aMistakeInTheTlsKeysOfANamedListenerFailsTheStartWithNothingListening() {
        Map<String, String> config = admin();
        config.put("vidocq.chappe.listener.admin.tls.protocols", "TLSv9");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> start(config));
        assertTrue(e.getMessage().contains("vidocq.chappe.listener.admin.tls.protocols"), e.getMessage());
        assertTrue(bootstrap.boundAddresses().isEmpty());
    }

    @Test
    void theKeyAliasChoosesTheCertificateTheListenerServes() throws Exception {
        Map<String, String> config = new HashMap<>(ports());
        config.put("vidocq.tls.key-store", files.twoKeyStore().toString());
        config.put("vidocq.tls.key-store-password", TlsFiles.PASSWORD);
        config.put("vidocq.tls.key-alias", TlsFiles.SECOND_ALIAS);
        start(config);

        assertEquals("anonymous", get(files.clientTrusting(files.secondCertificate()), "https", "https").body());
        SSLContext trustsTheOther = files.anonymousClient();
        assertThrows(IOException.class, () -> get(trustsTheOther, "https", "https"),
                "the entry 'server' is not the one served");
    }

    @Test
    void aClientOfAProtocolTheConfigurationLeavesOutFailsTheHandshake() throws Exception {
        Map<String, String> config = pem();
        config.put("vidocq.tls.protocols", "TLSv1.3");
        start(config);

        assertEquals("TLSv1.3", get(files.anonymousClient(), protocol("TLSv1.3")).sslSession().orElseThrow()
                .getProtocol());
        SSLContext client = files.anonymousClient();
        SSLParameters tls12 = protocol("TLSv1.2");
        assertThrows(IOException.class, () -> get(client, tls12));
    }

    @Test
    void tls12IsSpokenByDefault() throws Exception {
        start(pem());

        assertEquals("TLSv1.2", get(files.anonymousClient(), protocol("TLSv1.2")).sslSession().orElseThrow()
                .getProtocol());
    }

    @Test
    void theHandshakeNegotiatesACipherSuiteOfTheConfiguration() throws Exception {
        Map<String, String> config = pem();
        config.put("vidocq.tls.cipher-suites", "TLS_CHACHA20_POLY1305_SHA256,TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");
        start(config);

        assertEquals("TLS_CHACHA20_POLY1305_SHA256", get(files.anonymousClient(), protocol("TLSv1.3")).sslSession()
                .orElseThrow().getCipherSuite());
        assertEquals("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", get(files.anonymousClient(), protocol("TLSv1.2"))
                .sslSession().orElseThrow().getCipherSuite());
    }

    @Test
    void theStartupReportSaysWhatEachTlsListenerSpeaks() {
        Map<String, String> config = admin();
        config.putAll(pem());
        config.put("vidocq.chappe.listener.admin.tls.protocols", "TLSv1.3");
        start(config);

        assertEquals(Optional.of("TLSv1.3, TLSv1.2, the JDK's cipher suites"),
                ChappeMountPoint.instance().tlsDescription("https"));
        assertEquals(Optional.of("TLSv1.3, the JDK's cipher suites"),
                ChappeMountPoint.instance().tlsDescription("admin"));
        assertEquals(Optional.empty(), ChappeMountPoint.instance().tlsDescription(ChappeListener.DEFAULT));

        ChappeListenersSectionTest.Recorded section = new ChappeListenersSectionTest.Recorded();
        new ChappeEngineExtension().contribute(ChappeListenersSectionTest.detailed(), section);

        assertEquals("https://127.0.0.1:" + port("admin") + "/", section.listeners.get("admin"));
        assertEquals(List.of("admin tls", "https tls"), section.other);
    }

    @Test
    void aTlsListenerNamedHttpsIsReportedOnceWhenVidocqTlsGivesNoKeyMaterial() {
        Map<String, String> config = new HashMap<>(ports());
        config.remove("vidocq.https.port");
        config.put("vidocq.chappe.listeners", "default,https");
        config.put("vidocq.chappe.listener.https.host", "127.0.0.1");
        config.put("vidocq.chappe.listener.https.port", "0");
        config.put("vidocq.chappe.listener.https.tls.cert", files.serverCert.toString());
        config.put("vidocq.chappe.listener.https.tls.key", files.serverKey.toString());
        start(config);

        ChappeListenersSectionTest.Recorded section = new ChappeListenersSectionTest.Recorded();
        new ChappeEngineExtension().contribute(ChappeListenersSectionTest.detailed(), section);

        assertEquals("2 listeners", section.summary);
        assertEquals(List.of("https tls"), section.other);
    }

    /** The {@code default} listener and an {@code admin} one with its own PEM key material. */
    private static Map<String, String> admin() {
        Map<String, String> config = new HashMap<>(ports());
        config.remove("vidocq.https.port");
        config.put("vidocq.chappe.listeners", "default,admin");
        config.put("vidocq.chappe.listener.admin.host", "127.0.0.1");
        config.put("vidocq.chappe.listener.admin.port", "0");
        config.put("vidocq.chappe.listener.admin.tls.cert", files.serverCert.toString());
        config.put("vidocq.chappe.listener.admin.tls.key", files.serverKey.toString());
        return config;
    }

    private static SSLParameters protocol(String protocol) {
        SSLParameters parameters = new SSLParameters();
        parameters.setProtocols(new String[] {protocol});
        return parameters;
    }

    /** {@code GET /who} on the {@code https} listener, by a client that speaks {@code parameters} only. */
    private HttpResponse<String> get(SSLContext tls, SSLParameters parameters) throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).sslContext(tls)
                .sslParameters(parameters).build()) {
            return client.send(HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port("https") + "/who"))
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static Map<String, String> ports() {
        return Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "0",
                "vidocq.https.port", "0");
    }

    private static Map<String, String> pem() {
        Map<String, String> config = new HashMap<>(ports());
        config.put("vidocq.tls.cert", files.serverCert.toString());
        config.put("vidocq.tls.key", files.serverKey.toString());
        return config;
    }

    private void start(Map<String, String> config) {
        bootstrap.onStart(new FakeExtensionContext(TestConfig.of(config)));
    }

    private int port(String listener) {
        return bootstrap.boundAddresses().get(listener).getPort();
    }

    /** {@code GET /who} on {@code listener}, with {@code tls} as the client's context when it is not {@code null}. */
    private HttpResponse<String> get(SSLContext tls, String scheme, String listener)
            throws IOException, InterruptedException {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30));
        if (tls != null) {
            builder.sslContext(tls);
        }
        try (HttpClient client = builder.build()) {
            return client.send(HttpRequest.newBuilder(URI.create(scheme + "://127.0.0.1:" + port(listener) + "/who"))
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void aDeclaredListenerAskingForTlsIsServedPlainAndSaysSo() {
        ChappeMountPoint.instance().declareListener(new ChappeListener("admin", "127.0.0.1", 0, true),
                ListenerOptions.DEFAULTS);
        start(Map.of("vidocq.chappe.listener.default.host", "127.0.0.1", "vidocq.chappe.listener.default.port", "0"));

        assertTrue(ChappeMountPoint.instance().boundUrl("admin").orElseThrow().startsWith("http://"));
    }

    @Test
    void withoutTheDefaultListenerTheHttpsListenerBindsTheHttpHost() throws Exception {
        // BUG-20261221-42: it bound every address, and its start-up line said localhost.
        ChappeMountPoint.instance().router("internal").get("/who", ChappeServerHttpsTest::who);
        Map<String, String> config = new HashMap<>();
        config.put("vidocq.chappe.listeners", "internal");
        config.put("vidocq.chappe.listener.internal.host", "127.0.0.1");
        config.put("vidocq.chappe.listener.internal.port", "0");
        config.put("vidocq.http.host", "127.0.0.1");
        config.put("vidocq.https.port", "0");
        config.put("vidocq.tls.cert", files.serverCert.toString());
        config.put("vidocq.tls.key", files.serverKey.toString());
        start(config);

        assertEquals("127.0.0.1", bootstrap.boundAddresses().get("https").getAddress().getHostAddress());
        assertEquals("anonymous", get(files.anonymousClient(), "https", "https").body());
    }

    @Test
    void theStartupLineOfAListenerOnEveryAddressSaysSo() {
        try (LogRecords logs = new LogRecords(ChappeServerBootstrap.class.getName())) {
            start(Map.of("vidocq.chappe.listener.default.port", "0"));

            int port = port(ChappeListener.DEFAULT);
            // 0.0.0.0, or [::] on a dual-stack machine, where the JDK binds the IPv6 wildcard
            String start = "Chappe listener 'default' started on http://localhost:" + port + "/ (bound to every address, ";
            assertTrue(logs.messages(Level.INFO).stream().anyMatch(line -> line.equals(start + "0.0.0.0:" + port + ")")
                            || line.equals(start + "[::]:" + port + ")")),
                    logs.messages().toString());
        }
    }

    @Test
    void noKeyMaterialStartsNoHttpsListener() {
        start(Map.of("vidocq.chappe.listener.default.host", "127.0.0.1", "vidocq.chappe.listener.default.port", "0"));

        assertFalse(bootstrap.boundAddresses().containsKey("https"));
    }
}
