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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The assembled runtime behind a reverse proxy that ends TLS (Vidocq/vidocq#884). The test is the proxy: it connects
 * from {@code 127.0.0.1} over plain HTTP and writes the forwarding headers. With {@code vidocq.http.proxy.trusted},
 * the Servlet API ({@code getScheme}, {@code isSecure}, {@code getRemoteAddr}, {@code getServerName},
 * {@code getServerPort}, {@code getRequestURL}, the {@code Location} of {@code sendRedirect}), the REST
 * {@code UriInfo} and the {@code CONFIDENTIAL} constraint all see the request the client sent to the proxy; without
 * it, or from a peer that is not a trusted proxy, the headers say nothing.
 */
class FoyServletForwardedTest {

    private static final String FORWARDED = "Forwarded";
    private static final String BY_THE_PROXY = "for=203.0.113.9;proto=https;host=shop.example";

    /** {@code /greeting} needs a confidential transport. */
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
    void theHeadersSayNothingByDefault() throws Exception {
        boot(Map.of());

        assertEquals("http|false|127.0.0.1|127.0.0.1|" + port + "|http://127.0.0.1:" + port + "/request-view",
                get("/request-view", FORWARDED, BY_THE_PROXY).body());
        assertEquals("http://127.0.0.1:" + port + "/api/|http://127.0.0.1:" + port + "/api/items/where|false",
                get("/api/items/where", FORWARDED, BY_THE_PROXY).body());
        assertEquals(403, get("/greeting", FORWARDED, BY_THE_PROXY).statusCode(),
                "no HTTPS listener and no trusted proxy: the confidential resource has nowhere to send the client");
    }

    @Test
    void theServletApiSeesTheRequestTheClientSentToTheTrustedProxy() throws Exception {
        boot(Map.of("vidocq.http.proxy.trusted", "127.0.0.1"));

        assertEquals("https|true|203.0.113.9|shop.example|443|https://shop.example/request-view",
                get("/request-view", FORWARDED, BY_THE_PROXY).body());
        assertEquals("https|true|203.0.113.9|shop.example|8443|https://shop.example:8443/request-view",
                get("/request-view", FORWARDED, "for=203.0.113.9;proto=https;host=\"shop.example:8443\"").body());
        HttpResponse<String> redirect = get("/request-view?to=/elsewhere", FORWARDED, BY_THE_PROXY);
        assertEquals(302, redirect.statusCode());
        assertEquals(Optional.of("https://shop.example/elsewhere"), redirect.headers().firstValue("Location"));
    }

    @Test
    void theRestUriInfoSeesTheRequestTheClientSentToTheTrustedProxy() throws Exception {
        boot(Map.of("vidocq.http.proxy.trusted", "127.0.0.0/8"));

        assertEquals("https://shop.example/api/|https://shop.example/api/items/where|true",
                get("/api/items/where", FORWARDED, BY_THE_PROXY).body());
    }

    @Test
    void aRequestForwardedAsHttpsIsConfidentialAndOneForwardedAsHttpIsSentToTheProxy() throws Exception {
        // 443: the HTTPS port of the proxy, which the runtime cannot know.
        boot(Map.of("vidocq.http.proxy.trusted", "127.0.0.1", "vidocq.servlet.confidential-port", "443"));

        HttpResponse<String> overHttps = get("/greeting", FORWARDED, BY_THE_PROXY);
        assertEquals(200, overHttps.statusCode(), overHttps.body());
        assertEquals(GreetingServlet.TEXT, overHttps.body());

        HttpResponse<String> overHttp = get("/greeting?lang=fr", FORWARDED,
                "for=203.0.113.9;proto=http;host=shop.example");
        assertEquals(302, overHttp.statusCode(), overHttp.body());
        assertEquals(Optional.of("https://shop.example/greeting?lang=fr"), overHttp.headers().firstValue("Location"));
    }

    @Test
    void theSessionCookieIsSecureForARequestForwardedAsHttps() throws Exception {
        boot(Map.of("vidocq.http.proxy.trusted", "127.0.0.1"));

        // A plain listener: only the scheme the trusted proxy forwarded makes the cookie Secure.
        assertTrue(secure(sessionCookie(get("/cart?add=a", FORWARDED, BY_THE_PROXY))));
        assertFalse(secure(sessionCookie(get("/cart?add=a", FORWARDED,
                "for=203.0.113.9;proto=http;host=shop.example"))));
        assertFalse(secure(sessionCookie(get("/cart?add=a"))));
    }

    @Test
    void theSessionCookieOfAPeerThatIsNotATrustedProxyIsNotSecure() throws Exception {
        boot(Map.of("vidocq.http.proxy.trusted", "10.0.0.0/8"));

        assertFalse(secure(sessionCookie(get("/cart?add=a", FORWARDED, BY_THE_PROXY, "X-Forwarded-Proto",
                "https"))));
    }

    @Test
    void theXForwardedHeadersAreReadWhenAskedFor() throws Exception {
        boot(Map.of("vidocq.http.proxy.trusted", "127.0.0.1", "vidocq.http.proxy.headers", "x-forwarded"));

        assertEquals("https|true|203.0.113.9|shop.example|443|https://shop.example/request-view",
                get("/request-view", "X-Forwarded-For", "192.0.2.1, 203.0.113.9", "X-Forwarded-Proto", "https",
                        "X-Forwarded-Host", "shop.example", "X-Forwarded-Port", "443").body());
        assertEquals("https://shop.example/api/|https://shop.example/api/items/where|true",
                get("/api/items/where", "X-Forwarded-Proto", "https", "X-Forwarded-Host", "shop.example").body());
    }

    @Test
    void aPeerThatIsNotATrustedProxyIsNotBelieved() throws Exception {
        boot(Map.of("vidocq.http.proxy.trusted", "10.0.0.0/8, 192.168.0.0/16"));

        assertEquals("http|false|127.0.0.1|127.0.0.1|" + port + "|http://127.0.0.1:" + port + "/request-view",
                get("/request-view", FORWARDED, BY_THE_PROXY, "X-Forwarded-Proto", "https").body());
        assertEquals("http://127.0.0.1:" + port + "/api/|http://127.0.0.1:" + port + "/api/items/where|false",
                get("/api/items/where", FORWARDED, BY_THE_PROXY).body());
    }

    /** The session cookie a response sets: {@code /cart} opens a session. */
    private static String sessionCookie(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return response.headers().allValues("Set-Cookie").stream()
                .filter(cookie -> cookie.startsWith("JSESSIONID="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no session cookie: " + response.headers().map()));
    }

    /** Whether a {@code Set-Cookie} value carries the {@code Secure} attribute. */
    private static boolean secure(String cookie) {
        return Pattern.compile(";\\s*Secure\\s*(;|$)", Pattern.CASE_INSENSITIVE).matcher(cookie).find();
    }

    /** Boots the application on plain HTTP, port 0, with {@code extra} on top. */
    private void boot(Map<String, String> extra) throws Exception {
        Map<String, String> config = new HashMap<>(Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "0"));
        config.putAll(extra);
        config.forEach((key, value) -> {
            System.setProperty(key, value);
            keys.add(key);
        });
        Path dir = Files.createTempDirectory("vidocq-it-forwarded-");
        Path webInf = Files.createDirectories(dir.resolve("WEB-INF"));
        Files.writeString(webInf.resolve("web.xml"), CONFIDENTIAL_WEB_XML);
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

    /** A GET as the proxy sends it, with {@code headers} as name and value pairs. */
    private HttpResponse<String> get(String target, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target))
                .timeout(Duration.ofSeconds(30)).GET();
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        try (HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(30)).build()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
