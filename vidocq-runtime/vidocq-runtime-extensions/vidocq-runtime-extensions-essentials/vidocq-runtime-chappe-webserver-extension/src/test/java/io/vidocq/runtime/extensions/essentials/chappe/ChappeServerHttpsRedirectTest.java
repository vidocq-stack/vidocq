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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code vidocq.http.insecure-requests=redirect}, over real sockets: the plain listener answers every request with a
 * 308 to the same URL on the port the HTTPS listener bound, and serves nothing of the application.
 */
class ChappeServerHttpsRedirectTest {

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
                .post("/echo", request -> Response.ok("POST "
                        + new String(request.body().asInputStream().readAllBytes(), StandardCharsets.UTF_8)));
    }

    @AfterEach
    void tearDown() {
        bootstrap.onStop();
        ChappeMountPoint.uninstall();
    }

    @Test
    void aPlainRequestIsRedirectedToTheSameUrlOnTheBoundHttpsPort() throws Exception {
        try (LogRecords logs = new LogRecords(ChappeServerBootstrap.class.getName())) {
            start("redirect");

            HttpResponse<String> response = send(HttpClient.Redirect.NEVER,
                    request("http", ChappeListener.DEFAULT, "/who%20is/there?a=1%2F2&b=c").GET());

            assertEquals(308, response.statusCode());
            assertEquals(Optional.of("https://127.0.0.1:" + port("https") + "/who%20is/there?a=1%2F2&b=c"),
                    response.headers().firstValue("Location"));
            assertEquals("", response.body());
            assertTrue(logs.messages(Level.INFO).contains("Chappe listener 'default' redirects every request to the"
                    + " 'https' listener (vidocq.http.insecure-requests=redirect)"), logs.messages().toString());
        }
    }

    @Test
    void aRouteThatDoesNotExistIsRedirectedToo() throws Exception {
        start("redirect");

        assertEquals(308, send(HttpClient.Redirect.NEVER,
                request("http", ChappeListener.DEFAULT, "/nothing/here").GET()).statusCode());
    }

    @Test
    void aClientThatFollowsSendsTheSameMethodAndBodyOverHttps() throws Exception {
        start("redirect");

        HttpResponse<String> response = send(HttpClient.Redirect.NORMAL, request("http", ChappeListener.DEFAULT,
                "/echo").POST(HttpRequest.BodyPublishers.ofString("kept")));

        assertEquals(200, response.statusCode());
        assertEquals("POST kept", response.body());
        assertEquals("https", response.uri().getScheme());
    }

    @Test
    void theHttpsListenerStillServes() throws Exception {
        start("redirect");

        assertEquals("tls", send(HttpClient.Redirect.NEVER, request("https", "https", "/who").GET()).body());
    }

    @Test
    void enabledServesPlainRequestsAsBefore() throws Exception {
        start("enabled");

        HttpResponse<String> response = send(HttpClient.Redirect.NEVER,
                request("http", ChappeListener.DEFAULT, "/who").GET());
        assertEquals(200, response.statusCode());
        assertEquals("plain", response.body());
        assertFalse(ChappeMountPoint.instance().redirectsToHttps(ChappeListener.DEFAULT));
    }

    @Test
    void theHostOfTheRedirectIsTheOneTheClientNamed() throws Exception {
        start("redirect");

        assertEquals("https://app.example.org:" + port("https") + "/who", location(raw("app.example.org:8080")));
        assertEquals("https://[::1]:" + port("https") + "/who", location(raw("[::1]:8080")));
    }

    @Test
    void aHostThatCannotBeCopiedIntoALocationIsRefused() throws Exception {
        start("redirect");

        for (String host : List.of("user@evil.example", "evil.example/@x", "a b", "[::1]x", "[]", "host:port",
                "host:123456", "")) {
            String response = raw(host);
            assertTrue(response.startsWith("HTTP/1.1 400 "), host + ": " + response);
            assertFalse(response.toLowerCase(java.util.Locale.ROOT).contains("location:"), host + ": " + response);
        }
    }

    @Test
    void theRedirectFollowsThePortOfTheHttpsListenerAfterAResume() throws Exception {
        start("redirect");

        bootstrap.suspend();
        bootstrap.resume();

        assertEquals(Optional.of("https://127.0.0.1:" + port("https") + "/who"),
                send(HttpClient.Redirect.NEVER, request("http", ChappeListener.DEFAULT, "/who").GET())
                        .headers().firstValue("Location"));
    }

    @Test
    void theMountPointGivesThePortEachListenerBound() {
        start("redirect");

        assertEquals(OptionalInt.of(port("https")), ChappeMountPoint.instance().boundPort("https"));
        assertEquals(OptionalInt.of(port(ChappeListener.DEFAULT)),
                ChappeMountPoint.instance().boundPort(ChappeListener.DEFAULT));
        assertEquals(OptionalInt.empty(), ChappeMountPoint.instance().boundPort("admin"));

        ChappeMountPoint mountPoint = ChappeMountPoint.instance();
        bootstrap.onStop();
        assertEquals(OptionalInt.empty(), mountPoint.boundPort("https"), "forgotten once stopped");
        assertFalse(mountPoint.redirectsToHttps(ChappeListener.DEFAULT));
    }

    @Test
    void theStartupReportSaysTheDefaultListenerRedirects() {
        start("redirect");

        ChappeListenersSectionTest.Recorded detailed = new ChappeListenersSectionTest.Recorded();
        new ChappeEngineExtension().contribute(ChappeListenersSectionTest.detailed(), detailed);
        assertEquals(List.of(ChappeListener.DEFAULT, "https"), List.copyOf(detailed.listeners.keySet()));
        assertEquals(List.of("default redirects to", "https tls"), detailed.other);

        ChappeListenersSectionTest.Recorded summary = new ChappeListenersSectionTest.Recorded();
        new ChappeEngineExtension().contribute(ChappeListenersSectionTest.summary(), summary);
        assertEquals("default http://127.0.0.1:" + port(ChappeListener.DEFAULT) + "/ (redirects to https), "
                + "https https://127.0.0.1:" + port("https") + "/", summary.summary);
    }

    private void start(String insecureRequests) {
        Map<String, String> config = new HashMap<>(Map.of(
                "vidocq.chappe.listener.default.host", "127.0.0.1",
                "vidocq.chappe.listener.default.port", "0",
                "vidocq.https.port", "0",
                "vidocq.tls.cert", files.serverCert.toString(),
                "vidocq.tls.key", files.serverKey.toString(),
                "vidocq.http.insecure-requests", insecureRequests));
        bootstrap.onStart(new FakeExtensionContext(TestConfig.of(config)));
    }

    private int port(String listener) {
        return bootstrap.boundAddresses().get(listener).getPort();
    }

    private HttpRequest.Builder request(String scheme, String listener, String target) {
        return HttpRequest.newBuilder(URI.create(scheme + "://127.0.0.1:" + port(listener) + target))
                .timeout(Duration.ofSeconds(30));
    }

    private static HttpResponse<String> send(HttpClient.Redirect redirect, HttpRequest.Builder request)
            throws Exception {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30))
                .sslContext(files.anonymousClient()).followRedirects(redirect).build()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** The head of the answer of the plain listener to {@code GET /who} with {@code host} as its Host header. */
    private String raw(String host) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(ChappeListener.DEFAULT))) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /who HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static String location(String response) {
        for (String line : response.split("\r\n", -1)) {
            if (line.regionMatches(true, 0, "location:", 0, 9)) {
                return line.substring(9).trim();
            }
        }
        throw new AssertionError("no Location in " + response);
    }
}
