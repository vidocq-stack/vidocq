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
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code vidocq.http.proxy.*} over real sockets: the test is the reverse proxy, at {@code 127.0.0.1}, and writes the
 * forwarding headers a proxy would. A route answers what it sees of the request:
 * {@code scheme|secure|remote address|Host|tls or plain|Forwarded}.
 */
class ChappeServerForwardedTest {

    private static final String HSTS = "Strict-Transport-Security";
    private static final String TRUSTED = "vidocq.http.proxy.trusted";
    private static final String FORWARDED = "Forwarded";
    private static final String BY_THE_PROXY = "for=203.0.113.9;proto=https;host=shop.example";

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
        ChappeMountPoint.instance().router(ChappeListener.DEFAULT).get("/seen", request -> Response.ok(String.join("|",
                request.scheme(), String.valueOf(request.isSecure()),
                request.remoteAddress().getAddress().getHostAddress(), request.header("Host").orElse("none"),
                request.tls().isPresent() ? "tls" : "plain", request.header(FORWARDED).orElse("none"))));
    }

    @AfterEach
    void tearDown() {
        bootstrap.onStop();
        ChappeMountPoint.uninstall();
    }

    @Test
    void noHeaderIsReadByDefault() throws Exception {
        start(plain());

        HttpResponse<String> response = get("http", ChappeListener.DEFAULT, "/seen", FORWARDED, BY_THE_PROXY);

        assertEquals("http|false|127.0.0.1|127.0.0.1:" + port(ChappeListener.DEFAULT) + "|plain|" + BY_THE_PROXY,
                response.body());
        assertEquals(Optional.empty(), ChappeMountPoint.instance().trustedProxies(ChappeListener.DEFAULT));
    }

    @Test
    void aTrustedProxySaysTheSchemeTheClientAndTheHost() throws Exception {
        Map<String, String> config = plain();
        config.put(TRUSTED, "127.0.0.1");
        start(config);

        assertEquals("https|true|203.0.113.9|shop.example|plain|" + BY_THE_PROXY,
                get("http", ChappeListener.DEFAULT, "/seen", FORWARDED, BY_THE_PROXY).body());
        // the proxy forwards nothing: the connection speaks for itself
        assertEquals("http|false|127.0.0.1|127.0.0.1:" + port(ChappeListener.DEFAULT) + "|plain|none",
                get("http", ChappeListener.DEFAULT, "/seen").body());
    }

    @Test
    void aPeerThatIsNotATrustedProxyIsNotBelievedAndItsHeadersAreRemoved() throws Exception {
        Map<String, String> config = plain();
        config.put(TRUSTED, "10.0.0.0/8, ::1");
        start(config);

        assertEquals("http|false|127.0.0.1|127.0.0.1:" + port(ChappeListener.DEFAULT) + "|plain|none",
                get("http", ChappeListener.DEFAULT, "/seen", FORWARDED, BY_THE_PROXY, "X-Forwarded-Proto", "https")
                        .body());
    }

    @Test
    void theXForwardedHeadersAreReadWhenAskedFor() throws Exception {
        Map<String, String> config = plain();
        config.put(TRUSTED, "127.0.0.0/8");
        config.put("vidocq.http.proxy.headers", "x-forwarded");
        start(config);

        assertEquals("https|true|203.0.113.9|shop.example:8443|plain|none", get("http", ChappeListener.DEFAULT,
                "/seen", "X-Forwarded-For", "192.0.2.1, 203.0.113.9", "X-Forwarded-Proto", "https",
                "X-Forwarded-Host", "shop.example", "X-Forwarded-Port", "8443").body());
        // the other style is not read
        assertEquals("http|false|127.0.0.1|127.0.0.1:" + port(ChappeListener.DEFAULT) + "|plain|" + BY_THE_PROXY,
                get("http", ChappeListener.DEFAULT, "/seen", FORWARDED, BY_THE_PROXY).body());
    }

    @Test
    void aHeaderThatCannotBeReadNeverFailsTheRequest() throws Exception {
        Map<String, String> config = plain();
        config.put(TRUSTED, "127.0.0.1");
        start(config);

        for (String header : List.of(";;=,\"", "for=\"[::1", "for=client;proto=ftp;host=a/b", "proto=https;proto=http",
                "for=1.2.3.4:99999999999;host=\"\"")) {
            HttpResponse<String> response = get("http", ChappeListener.DEFAULT, "/seen", FORWARDED, header);

            assertEquals(200, response.statusCode(), header);
            assertTrue(response.body().startsWith("http|false|"), header + ": " + response.body());
        }
    }

    @Test
    void theHttpsListenerTrustsTheSameProxiesAndStillShowsItsTlsSession() throws Exception {
        Map<String, String> config = https();
        config.put(TRUSTED, "127.0.0.1");
        start(config);

        assertEquals("http|false|203.0.113.9|shop.example|tls|for=203.0.113.9;proto=http;host=shop.example",
                get("https", "https", "/seen", FORWARDED, "for=203.0.113.9;proto=http;host=shop.example").body());
        assertEquals("https|true|203.0.113.9|shop.example|plain|" + BY_THE_PROXY,
                get("http", ChappeListener.DEFAULT, "/seen", FORWARDED, BY_THE_PROXY).body());
    }

    @Test
    void hstsFollowsTheSchemeTheClientUsed() throws Exception {
        Map<String, String> config = https();
        config.put(TRUSTED, "127.0.0.1");
        config.put("vidocq.https.hsts.max-age", "PT1H");
        start(config);

        assertEquals(List.of("max-age=3600"), get("https", "https", "/seen").headers().allValues(HSTS));
        assertEquals(List.of("max-age=3600"),
                get("https", "https", "/seen", FORWARDED, BY_THE_PROXY).headers().allValues(HSTS));
        assertEquals(List.of(), get("https", "https", "/seen", FORWARDED, "for=203.0.113.9;proto=http").headers()
                .allValues(HSTS), "the client reads the response over plain HTTP");
        assertEquals(List.of(), get("http", ChappeListener.DEFAULT, "/seen", FORWARDED, BY_THE_PROXY).headers()
                .allValues(HSTS), "HSTS is the header of a TLS listener: the proxy that ends TLS sends its own");
    }

    @Test
    void theRedirectToHttpsServesWhatAProxyForwardedAsHttps() throws Exception {
        Map<String, String> config = https();
        config.put(TRUSTED, "127.0.0.1");
        config.put("vidocq.http.insecure-requests", "redirect");
        start(config);

        HttpResponse<String> served = get("http", ChappeListener.DEFAULT, "/seen", FORWARDED, BY_THE_PROXY);
        assertEquals(200, served.statusCode());
        assertEquals("https|true|203.0.113.9|shop.example|plain|" + BY_THE_PROXY, served.body());

        HttpResponse<String> redirected = get("http", ChappeListener.DEFAULT, "/seen?a=1", FORWARDED,
                "for=203.0.113.9;proto=http;host=shop.example");
        assertEquals(308, redirected.statusCode());
        assertEquals(Optional.of("https://shop.example/seen?a=1"), redirected.headers().firstValue("Location"),
                "the port of the proxy, not the one the HTTPS listener bound");

        HttpResponse<String> direct = get("http", ChappeListener.DEFAULT, "/seen");
        assertEquals(308, direct.statusCode());
        assertEquals(Optional.of("https://127.0.0.1:" + port("https") + "/seen"),
                direct.headers().firstValue("Location"));
    }

    @Test
    void withoutTrustedProxiesTheRedirectBelievesNoHeader() throws Exception {
        Map<String, String> config = https();
        config.put("vidocq.http.insecure-requests", "redirect");
        start(config);

        HttpResponse<String> response = get("http", ChappeListener.DEFAULT, "/seen", FORWARDED, BY_THE_PROXY);

        assertEquals(308, response.statusCode());
        assertEquals(Optional.of("https://127.0.0.1:" + port("https") + "/seen"),
                response.headers().firstValue("Location"));
    }

    @Test
    void aNamedListenerHasItsOwnProxies() throws Exception {
        ChappeMountPoint.instance().router("admin").get("/seen", request -> Response.ok(request.scheme() + "|"
                + request.remoteAddress().getAddress().getHostAddress()));
        Map<String, String> config = plain();
        config.put("vidocq.chappe.listeners", "default,admin");
        config.put("vidocq.chappe.listener.admin.host", "127.0.0.1");
        config.put("vidocq.chappe.listener.admin.port", "0");
        config.put("vidocq.chappe.listener.admin.proxy.trusted", "127.0.0.1");
        config.put("vidocq.chappe.listener.admin.proxy.headers", "x-forwarded");
        start(config);

        assertEquals("https|203.0.113.9", get("http", "admin", "/seen", "X-Forwarded-For", "203.0.113.9",
                "X-Forwarded-Proto", "https").body());
        assertTrue(get("http", ChappeListener.DEFAULT, "/seen", "X-Forwarded-For", "203.0.113.9",
                "X-Forwarded-Proto", "https").body().startsWith("http|false|127.0.0.1|"));
    }

    @Test
    void theStartupReportSaysWhoIsTrustedAndForgetsItOnceStopped() {
        Map<String, String> config = https();
        config.put(TRUSTED, "10.0.0.0/8, ::1");
        start(config);

        ChappeMountPoint mountPoint = ChappeMountPoint.instance();
        assertEquals(Optional.of("Forwarded from 10.0.0.0/8, ::1"), mountPoint.trustedProxies("default"));
        assertEquals(Optional.of("Forwarded from 10.0.0.0/8, ::1"), mountPoint.trustedProxies("https"));
        ChappeListenersSectionTest.Recorded section = new ChappeListenersSectionTest.Recorded();
        new ChappeEngineExtension().contribute(ChappeListenersSectionTest.detailed(), section);
        assertEquals(List.of("default trusted proxies", "https tls", "https trusted proxies"), section.other);

        bootstrap.onStop();
        assertEquals(Optional.empty(), mountPoint.trustedProxies("default"), "forgotten once stopped");
    }

    @Test
    void trustingEveryAddressIsAllowedAndSaidAtWarning() throws Exception {
        try (LogRecords logs = new LogRecords(ChappeServerBootstrap.class.getName())) {
            Map<String, String> config = plain();
            config.put(TRUSTED, "0.0.0.0/0");
            start(config);

            assertEquals(List.of("Chappe listener 'default' trusts every address as a proxy (0.0.0.0/0): any client"
                    + " can set the scheme, the address and the host its requests are seen with"),
                    logs.messages(Level.WARNING));
            assertTrue(get("http", ChappeListener.DEFAULT, "/seen", FORWARDED, BY_THE_PROXY).body()
                    .startsWith("https|true|203.0.113.9|"));
        }
    }

    @Test
    void aMistakeInTheKeysFailsTheStartWithNothingListening() {
        Map<String, String> config = plain();
        config.put(TRUSTED, "proxy.internal");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> start(config));

        assertTrue(e.getMessage().startsWith(TRUSTED + ": 'proxy.internal' is not an IP address or a CIDR range"),
                e.getMessage());
        assertEquals(List.of(), bootstrap.servers());
    }

    @Test
    void theProxyKeysAreClaimed() {
        assertTrue(bootstrap.configKeys().contains("vidocq.http.proxy.*"));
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

    private void start(Map<String, String> config) {
        bootstrap.onStart(new FakeExtensionContext(TestConfig.of(config)));
    }

    private int port(String listener) {
        return bootstrap.boundAddresses().get(listener).getPort();
    }

    /** A GET as a proxy at 127.0.0.1 sends it, with {@code headers} as name and value pairs. */
    private HttpResponse<String> get(String scheme, String listener, String target, String... headers)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(scheme + "://127.0.0.1:" + port(listener)
                + target)).timeout(Duration.ofSeconds(30)).GET();
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30))
                .sslContext(files.anonymousClient()).followRedirects(HttpClient.Redirect.NEVER).build()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
