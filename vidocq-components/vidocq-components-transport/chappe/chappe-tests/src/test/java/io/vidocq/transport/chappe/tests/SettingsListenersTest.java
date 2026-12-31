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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.settings.ChappeSettings;
import io.vidocq.transport.chappe.api.settings.Listeners;
import io.vidocq.transport.chappe.api.settings.ServerSettings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code ServerSettings.listen}: an application that uses Chappe alone starts one server per listener of its
 * {@link ChappeSettings}, on real sockets.
 */
class SettingsListenersTest {

    private static final Handler HELLO = request -> Response.ok(
            request.scheme() + " " + request.remoteAddress().getAddress().getHostAddress());

    @Test
    void eachListenerOfTheSettingsServesTheHandler() throws Exception {
        ChappeSettings settings = ChappeSettings.of(Map.of(
                "listeners",
                "default,admin",
                "http.host",
                "127.0.0.1",
                "http.port",
                "0",
                "listener.admin.host",
                "127.0.0.1",
                "listener.admin.port",
                "0"));

        try (Listeners listeners = ServerSettings.read(settings).listen(HELLO)) {
            assertEquals(List.of("default", "admin"), listeners.names());
            assertFalse(listeners.server("default").orElseThrow().isRunning(), "not started yet");
            listeners.start();

            for (String name : listeners.names()) {
                Server server = listeners.server(name).orElseThrow();
                assertEquals("http 127.0.0.1", get(server, Map.of()), name);
            }
            assertTrue(listeners.server("https").isEmpty(), "no key material, no HTTPS listener");
            Server admin = listeners.server("admin").orElseThrow();
            listeners.stop();
            assertFalse(admin.isRunning());
        }
    }

    /** {@code http.proxy.trusted}: the handler sees the request as its client sent it to the proxy. */
    @Test
    void aListenerSeesARequestAsItsTrustedProxiesForwardedIt() throws Exception {
        Map<String, String> values =
                new HashMap<>(Map.of("http.host", "127.0.0.1", "http.port", "0", "http.max-connections", "50"));
        Map<String, String> forwarded = Map.of("Forwarded", "for=203.0.113.9;proto=https");

        try (Listeners untrusting =
                ServerSettings.read(ChappeSettings.of(values)).listen(HELLO)) {
            untrusting.start();
            Server server = untrusting.server("default").orElseThrow();
            assertEquals("http 127.0.0.1", get(server, forwarded), "nobody is trusted: the header is not read");
            assertEquals(50, server.config().maxConnections());
        }

        values.put("http.proxy.trusted", "127.0.0.1");
        try (Listeners trusting = ServerSettings.read(ChappeSettings.of(values)).listen(HELLO)) {
            trusting.start();
            assertEquals("https 203.0.113.9", get(trusting.server("default").orElseThrow(), forwarded));
        }
    }

    /** {@code tls.*}: the {@code https} listener serves over TLS, next to the plain one. */
    @Test
    void theHttpsListenerServesOverTlsNextToTheDefaultOne(@TempDir Path dir) throws Exception {
        KeyStore keys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");

        try (Listeners listeners = ServerSettings.read(ChappeSettings.of(withTls(dir, keys, Map.of())))
                .listen(HELLO)) {
            assertEquals(List.of("default", "https"), listeners.names());
            listeners.start();

            assertEquals("http 127.0.0.1", get(listeners.server("default").orElseThrow(), Map.of()));
            HttpResponse<String> secure =
                    send(keys, "https", listeners.server("https").orElseThrow().port());
            assertEquals(200, secure.statusCode());
            assertEquals("https 127.0.0.1", secure.body());
        }
    }

    /** {@code http.insecure-requests=redirect}: the plain listener sends its client to the port HTTPS bound. */
    @Test
    void underRedirectThePlainListenerSendsItsClientToTheHttpsOne(@TempDir Path dir) throws Exception {
        KeyStore keys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        Map<String, String> values = withTls(dir, keys, Map.of("http.insecure-requests", "redirect"));

        try (Listeners listeners =
                ServerSettings.read(ChappeSettings.of(values)).listen(HELLO)) {
            listeners.start();
            int httpsPort = listeners.server("https").orElseThrow().port();

            HttpResponse<String> plain =
                    send(keys, "http", listeners.server("default").orElseThrow().port());

            assertEquals(308, plain.statusCode());
            assertEquals(
                    "https://127.0.0.1:" + httpsPort + "/",
                    plain.headers().firstValue("Location").orElseThrow());
            assertEquals("https 127.0.0.1", send(keys, "https", httpsPort).body());
        }
    }

    /** {@code http.insecure-requests=disabled}: no plain listener at all. */
    @Test
    void underDisabledOnlyTheHttpsListenerStarts(@TempDir Path dir) throws Exception {
        KeyStore keys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        Map<String, String> values = withTls(dir, keys, Map.of("http.insecure-requests", "disabled"));

        try (Listeners listeners =
                ServerSettings.read(ChappeSettings.of(values)).listen(HELLO)) {
            assertEquals(List.of("https"), listeners.names());
            listeners.start();

            assertEquals(
                    "https 127.0.0.1",
                    send(keys, "https", listeners.server("https").orElseThrow().port())
                            .body());
        }
    }

    /** A listener that cannot bind fails the start, and the listeners started before it are stopped. */
    @Test
    void aListenerThatCannotBindStopsThoseStartedBeforeIt() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ChappeSettings settings = ChappeSettings.of(Map.of(
                    "listeners", "default,admin",
                    "http.host", "127.0.0.1",
                    "http.port", "0",
                    "listener.admin.host", "127.0.0.1",
                    "listener.admin.port", String.valueOf(taken.getLocalPort())));

            try (Listeners listeners = ServerSettings.read(settings).listen(HELLO)) {
                assertThrows(RuntimeException.class, listeners::start);

                assertFalse(listeners.server("default").orElseThrow().isRunning(), "started first, stopped again");
                assertFalse(listeners.server("admin").orElseThrow().isRunning());
            }
        }
    }

    /** {@code more}, a plain listener on a free port and an HTTPS one whose key store is {@code keys}, in {@code dir}. */
    private static Map<String, String> withTls(Path dir, KeyStore keys, Map<String, String> more) throws Exception {
        Path store = dir.resolve("server.p12");
        try (OutputStream out = Files.newOutputStream(store)) {
            keys.store(out, TlsFixtures.PASSWORD);
        }
        Map<String, String> values = new HashMap<>(more);
        values.put("http.host", "127.0.0.1");
        values.put("http.port", "0");
        values.put("https.host", "127.0.0.1");
        values.put("https.port", "0");
        values.put("tls.key-store", store.toString());
        values.put("tls.key-store-password", new String(TlsFixtures.PASSWORD));
        return values;
    }

    /** One GET of {@code /}, redirects not followed, by a client that trusts the certificate of {@code keys}. */
    private static HttpResponse<String> send(KeyStore keys, String scheme, int port) throws Exception {
        KeyStore trust = TlsFixtures.trustStore(TlsFixtures.certificate(keys, "server"));
        HttpRequest request = HttpRequest.newBuilder(URI.create(scheme + "://127.0.0.1:" + port + "/"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        try (HttpClient client = HttpClient.newBuilder()
                .sslContext(TlsFixtures.context(null, trust))
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(2))
                .build()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String get(Server server, Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/"))
                .timeout(Duration.ofSeconds(5));
        headers.forEach(request::header);
        try (HttpClient client =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            HttpResponse<String> response = client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            return response.body();
        }
    }
}
