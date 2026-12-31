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

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HSTS over real TLS: {@code vidocq.https.hsts.*} and {@code vidocq.chappe.listener.<name>.hsts.*} add a
 * {@code Strict-Transport-Security} header to every response of a TLS listener, never to a plain one (RFC 6797
 * section 7.2), and leave alone the one the application set.
 */
class ChappeServerHstsTest {

    private static final String HSTS = "Strict-Transport-Security";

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
        ChappeMountPoint.instance().router(ChappeListener.DEFAULT)
                .get("/who", request -> Response.ok(request.tls().isPresent() ? "tls" : "plain"))
                .get("/own", request -> Response.builder().status(StatusCode.OK).header(HSTS, "max-age=5")
                        .body("own").build());
    }

    @AfterEach
    void tearDown() {
        bootstrap.onStop();
        ChappeMountPoint.uninstall();
    }

    @Test
    void noHeaderByDefault() throws Exception {
        start(https());

        assertEquals(List.of(), get("https", "https", "/who").headers().allValues(HSTS));
        assertEquals(Optional.empty(), ChappeMountPoint.instance().hstsHeader("https"));
    }

    @Test
    void theHttpsListenerSendsTheHeaderOnEveryResponse() throws Exception {
        Map<String, String> config = https();
        config.put("vidocq.https.hsts.max-age", "P365D");
        config.put("vidocq.https.hsts.include-sub-domains", "true");
        start(config);

        HttpResponse<String> ok = get("https", "https", "/who");
        assertEquals("tls", ok.body());
        assertEquals(List.of("max-age=31536000; includeSubDomains"), ok.headers().allValues(HSTS));
        HttpResponse<String> notFound = get("https", "https", "/nothing/here");
        assertEquals(404, notFound.statusCode());
        assertEquals(List.of("max-age=31536000; includeSubDomains"), notFound.headers().allValues(HSTS));
    }

    @Test
    void aPlainResponseNeverCarriesTheHeader() throws Exception {
        Map<String, String> config = https();
        config.put("vidocq.https.hsts.max-age", "P365D");
        start(config);

        HttpResponse<String> plain = get("http", ChappeListener.DEFAULT, "/who");
        assertEquals("plain", plain.body());
        assertEquals(List.of(), plain.headers().allValues(HSTS));
    }

    @Test
    void theRedirectToHttpsCarriesNoHeaderAndTheHttpsAnswerDoes() throws Exception {
        Map<String, String> config = https();
        config.put("vidocq.https.hsts.max-age", "P365D");
        config.put("vidocq.http.insecure-requests", "redirect");
        start(config);

        HttpResponse<String> redirect = get("http", ChappeListener.DEFAULT, "/who");
        assertEquals(308, redirect.statusCode());
        assertEquals(List.of(), redirect.headers().allValues(HSTS));
        assertEquals(List.of("max-age=31536000"), get("https", "https", "/who").headers().allValues(HSTS));
    }

    @Test
    void aHeaderTheApplicationSetIsNotOverridden() throws Exception {
        Map<String, String> config = https();
        config.put("vidocq.https.hsts.max-age", "P365D");
        start(config);

        assertEquals(List.of("max-age=5"), get("https", "https", "/own").headers().allValues(HSTS));
    }

    @Test
    void preloadIsSent() throws Exception {
        Map<String, String> config = https();
        config.put("vidocq.https.hsts.max-age", "P365D");
        config.put("vidocq.https.hsts.include-sub-domains", "true");
        config.put("vidocq.https.hsts.preload", "true");
        start(config);

        assertEquals(List.of("max-age=31536000; includeSubDomains; preload"),
                get("https", "https", "/who").headers().allValues(HSTS));
    }

    @Test
    void theHeaderIsSentAgainAfterAResume() throws Exception {
        Map<String, String> config = https();
        config.put("vidocq.https.hsts.max-age", "PT1H");
        start(config);

        bootstrap.suspend();
        bootstrap.resume();

        assertEquals(List.of("max-age=3600"), get("https", "https", "/who").headers().allValues(HSTS));
    }

    @Test
    void aNamedTlsListenerHasItsOwnKeys() throws Exception {
        ChappeMountPoint.instance().router("admin").get("/who", request -> Response.ok("admin"));
        Map<String, String> config = admin();
        config.put("vidocq.chappe.listener.admin.hsts.max-age", "PT1H");
        start(config);

        HttpResponse<String> admin = get("https", "admin", "/who");
        assertEquals("admin", admin.body());
        assertEquals(List.of("max-age=3600"), admin.headers().allValues(HSTS));
        assertEquals(List.of(), get("http", ChappeListener.DEFAULT, "/who").headers().allValues(HSTS));
    }

    @Test
    void theHstsOfTheHttpsListenerIsNotThatOfANamedListener() throws Exception {
        ChappeMountPoint.instance().router("admin").get("/who", request -> Response.ok("admin"));
        Map<String, String> config = admin();
        config.put("vidocq.tls.cert", files.serverCert.toString());
        config.put("vidocq.tls.key", files.serverKey.toString());
        config.put("vidocq.https.port", "0");
        config.put("vidocq.https.hsts.max-age", "P365D");
        start(config);

        assertEquals(List.of("max-age=31536000"), get("https", "https", "/who").headers().allValues(HSTS));
        assertEquals(List.of(), get("https", "admin", "/who").headers().allValues(HSTS));
    }

    @Test
    void theHstsKeysOfAPlainListenerFailTheStartWithNothingListening() {
        Map<String, String> config = plain();
        config.put("vidocq.chappe.listeners", "default,admin");
        config.put("vidocq.chappe.listener.admin.host", "127.0.0.1");
        config.put("vidocq.chappe.listener.admin.port", "0");
        config.put("vidocq.chappe.listener.admin.hsts.max-age", "P365D");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> start(config));
        assertTrue(e.getMessage().startsWith("vidocq.chappe.listener.admin.hsts.max-age set, but the listener"
                + " 'admin' speaks plain HTTP"), e.getMessage());
        assertEquals(Map.of(), bootstrap.boundAddresses());
    }

    @Test
    void theHstsKeysOfTheDefaultListenerFailTheStart() {
        Map<String, String> config = https();
        config.put("vidocq.chappe.listener.default.hsts.max-age", "P365D");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> start(config));
        assertTrue(e.getMessage().contains("vidocq.chappe.listener.default.hsts.max-age set"), e.getMessage());
        assertTrue(e.getMessage().contains("vidocq.https.hsts.*"), e.getMessage());
        assertEquals(Map.of(), bootstrap.boundAddresses());
    }

    @Test
    void theHstsKeysWithoutAnHttpsListenerFailTheStart() {
        Map<String, String> config = plain();
        config.put("vidocq.https.hsts.max-age", "P365D");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> start(config));
        assertTrue(e.getMessage().startsWith("vidocq.https.hsts.max-age set, but no server certificate"),
                e.getMessage());
    }

    @Test
    void aMistakeInTheHstsKeysFailsTheStartWithNothingListening() {
        Map<String, String> config = https();
        config.put("vidocq.https.hsts.max-age", "365 days");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> start(config));
        assertTrue(e.getMessage().startsWith("vidocq.https.hsts.max-age "), e.getMessage());
        assertEquals(Map.of(), bootstrap.boundAddresses());
    }

    @Test
    void theStartupReportSaysWhatEachListenerSends() {
        ChappeMountPoint.instance().router("admin").get("/who", request -> Response.ok("admin"));
        Map<String, String> config = admin();
        config.put("vidocq.tls.cert", files.serverCert.toString());
        config.put("vidocq.tls.key", files.serverKey.toString());
        config.put("vidocq.https.port", "0");
        config.put("vidocq.https.hsts.max-age", "P365D");
        config.put("vidocq.https.hsts.include-sub-domains", "true");
        start(config);

        assertEquals(Optional.of("max-age=31536000; includeSubDomains"),
                ChappeMountPoint.instance().hstsHeader("https"));
        assertEquals(Optional.empty(), ChappeMountPoint.instance().hstsHeader("admin"));
        ChappeListenersSectionTest.Recorded section = new ChappeListenersSectionTest.Recorded();
        new ChappeEngineExtension().contribute(ChappeListenersSectionTest.detailed(), section);
        assertEquals(List.of("admin tls", "https tls", "https hsts"), section.other);

        ChappeMountPoint mountPoint = ChappeMountPoint.instance();
        bootstrap.onStop();
        assertEquals(Optional.empty(), mountPoint.hstsHeader("https"), "forgotten once stopped");
    }

    private static Map<String, String> plain() {
        return new HashMap<>(Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "0"));
    }

    private static Map<String, String> https() {
        Map<String, String> config = plain();
        config.put("vidocq.https.port", "0");
        config.put("vidocq.tls.cert", files.serverCert.toString());
        config.put("vidocq.tls.key", files.serverKey.toString());
        return config;
    }

    /** The {@code default} listener and an {@code admin} one with its own PEM key material. */
    private static Map<String, String> admin() {
        Map<String, String> config = plain();
        config.put("vidocq.chappe.listeners", "default,admin");
        config.put("vidocq.chappe.listener.admin.host", "127.0.0.1");
        config.put("vidocq.chappe.listener.admin.port", "0");
        config.put("vidocq.chappe.listener.admin.tls.cert", files.serverCert.toString());
        config.put("vidocq.chappe.listener.admin.tls.key", files.serverKey.toString());
        return config;
    }

    private void start(Map<String, String> config) {
        bootstrap.onStart(new FakeExtensionContext(TestConfig.of(config)));
    }

    private HttpResponse<String> get(String scheme, String listener, String target) throws Exception {
        int port = bootstrap.boundAddresses().get(listener).getPort();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30))
                .sslContext(files.anonymousClient()).followRedirects(HttpClient.Redirect.NEVER).build()) {
            return client.send(HttpRequest.newBuilder(URI.create(scheme + "://127.0.0.1:" + port + target))
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
