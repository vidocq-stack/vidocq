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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Map;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.settings.ChappeSettings;
import io.vidocq.transport.chappe.api.settings.Listeners;
import io.vidocq.transport.chappe.api.settings.ServerSettings;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * HTTP/2 over plain HTTP with prior knowledge (h2c): served by default, refused by {@code http2Cleartext(false)}
 * and by the key {@code http.h2c=false}, which leave HTTP/1.1 and TLS with ALPN {@code h2} as they are.
 */
class Http2CleartextSwitchTest {

    private static final Handler HELLO = request -> Response.ok("hello");
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    /** An empty SETTINGS frame: length 0, type 0x4, no flag, stream 0. */
    private static final byte[] EMPTY_SETTINGS = {0, 0, 0, 0x4, 0, 0, 0, 0, 0};

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void aCleartextListenerServesThePrefaceByDefault() throws Exception {
        server = start(Server.builder());

        try (var h2 = H2TestConnection.open(server.port())) {
            assertEquals(524_288, h2.streamWindow(), "the server answered the preface with its SETTINGS");
        }
    }

    @Test
    void http2CleartextOffClosesAConnectionThatOpensWithThePreface() throws Exception {
        server = start(Server.builder().http2Cleartext(false));

        assertEquals(-1, firstByteAfterThePreface(server.port()), "closed, with nothing written");
        assertEquals(200, http1(server.port()), "HTTP/1.1 is served as before");
    }

    @Test
    void http2CleartextOffLeavesAlpnH2OverTls() throws Exception {
        KeyStore keys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        SSLContext client = TlsFixtures.context(null, TlsFixtures.trustStore(TlsFixtures.certificate(keys, "server")));
        server = start(Server.builder().http2Cleartext(false).tls(TlsFixtures.context(keys, null)));

        try (HttpClient http = HttpClient.newBuilder()
                .sslContext(client)
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(2))
                .build()) {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + server.port() + "/"))
                            .timeout(Duration.ofSeconds(5))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(HttpClient.Version.HTTP_2, response.version());
            assertEquals("hello", response.body());
        }
    }

    @Test
    void theKeyHttpH2cTurnsItOffOnTheListenersOfTheSettings() throws Exception {
        ChappeSettings off = ChappeSettings.of(Map.of("http.host", "127.0.0.1", "http.port", "0", "http.h2c", "false"));
        try (Listeners listeners = ServerSettings.read(off).listen(HELLO)) {
            listeners.start();
            int port = listeners.server("default").orElseThrow().port();

            assertEquals(-1, firstByteAfterThePreface(port));
            assertEquals(200, http1(port));
        }

        ChappeSettings on = ChappeSettings.of(Map.of("http.host", "127.0.0.1", "http.port", "0", "http.h2c", "TRUE"));
        try (Listeners listeners = ServerSettings.read(on).listen(HELLO)) {
            listeners.start();
            try (var h2 = H2TestConnection.open(
                    listeners.server("default").orElseThrow().port())) {
                assertEquals(524_288, h2.streamWindow());
            }
        }
    }

    @Test
    void aValueOfHttpH2cThatIsNeitherTrueNorFalseFailsNamingTheKey() {
        ChappeSettings settings = ChappeSettings.of(Map.of("http.h2c", "maybe"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ServerSettings.read(settings));
        assertEquals("http.h2c is true or false, got 'maybe'", e.getMessage());
    }

    private static Server start(Server.Builder builder) {
        Server started = builder.host("127.0.0.1").port(0).handler(HELLO).build();
        started.start();
        return started;
    }

    /**
     * Sends the preface and an empty SETTINGS frame, then reads one byte: {@code -1} when the server closed. A close
     * with bytes of the client still unread by the server is a reset, which is a close with nothing written too.
     */
    private static int firstByteAfterThePreface(int port) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5_000);
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(PREFACE);
            out.write(EMPTY_SETTINGS);
            out.flush();
            InputStream in = socket.getInputStream();
            return in.read();
        } catch (SocketException _) {
            return -1;
        }
    }

    private static int http1(int port) throws Exception {
        try (HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2))
                .build()) {
            return http.send(
                            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                                    .timeout(Duration.ofSeconds(5))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString())
                    .statusCode();
        }
    }
}
