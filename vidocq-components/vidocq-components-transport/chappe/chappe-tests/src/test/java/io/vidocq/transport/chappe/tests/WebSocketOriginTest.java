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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.security.KeyStore;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.tests.log.CapturingLoggerFinder;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.transport.chappe.websocket.WebSocketOrigins;
import io.vidocq.transport.chappe.websocket.WebSocketRoutes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The handshake checks of the native WebSocket routes: the origin policy against cross-site
 * WebSocket hijacking, and the {@code Sec-WebSocket-Key} of RFC 6455 §4.2.1 (CHAPPE-057).
 */
class WebSocketOriginTest {

    private static final WebSocketHandler HANDLER = new WebSocketHandler() {};

    private static final String ROUTER_LOGGER = "io.vidocq.transport.chappe.websocket.WebSocketRoute";

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    private Server server;

    @BeforeAll
    static void tls() throws Exception {
        KeyStore serverKeys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        KeyStore trustServer = TlsFixtures.trustStore(TlsFixtures.certificate(serverKeys, "server"));
        serverContext = TlsFixtures.context(serverKeys, trustServer);
        clientContext = TlsFixtures.context(null, trustServer);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void anotherOriginGets403AndAWarning() throws Exception {
        int port = start(Router.builder()
                .add(WebSocketRoutes.webSocket("/warned", HANDLER))
                .build());

        // An origin and a path no other test uses: the captured records are shared by every test.
        assertEquals(403, status(port, "/warned", Map.of("Origin", "http://warned.example")));
        boolean warned = CapturingLoggerFinder.RECORDS.stream()
                .anyMatch(r -> ROUTER_LOGGER.equals(r.logger())
                        && r.level() == System.Logger.Level.WARNING
                        && r.message().contains("http://warned.example")
                        && r.message().contains("/warned"));
        assertTrue(warned, "a refused origin must be logged at WARNING; records=" + CapturingLoggerFinder.RECORDS);
    }

    @Test
    void theWarningNamesTheSettingTheOriginsWereConfiguredBy() throws Exception {
        int port = start(Router.builder()
                .add(WebSocketRoutes.webSocket(
                        "/named",
                        HANDLER,
                        WebSocketOrigins.parse("http://localhost:5173").configuredBy("app.ws.origins")))
                .build());

        assertEquals(403, status(port, "/named", Map.of("Origin", "http://named.example")));
        assertTrue(
                warningFor("http://named.example").endsWith("not allowed by app.ws.origins"),
                "records=" + CapturingLoggerFinder.RECORDS);
    }

    @Test
    void theWarningNamesTheRouterBuilderMethodByDefault() throws Exception {
        int port = start(Router.builder()
                .add(WebSocketRoutes.webSocket("/defaulted", HANDLER))
                .build());

        assertEquals(403, status(port, "/defaulted", Map.of("Origin", "http://defaulted.example")));
        assertTrue(
                warningFor("http://defaulted.example")
                        .endsWith("not allowed by WebSocketRoutes.webSocket(pattern, handler, origins)"),
                "records=" + CapturingLoggerFinder.RECORDS);
    }

    @Test
    void theWarningCutsAndEscapesALongOriginAndPath() throws Exception {
        int port = start(Router.builder()
                .add(WebSocketRoutes.webSocket("/long/{x}", HANDLER))
                .build());

        assertEquals(
                403,
                status(
                        port,
                        "/long/" + "p".repeat(4_000),
                        Map.of("Origin", "http://cut.example/" + "o".repeat(4_000))));
        String line = warningFor("http://cut.example/");
        assertTrue(line.length() < 1_000, "length " + line.length());
        assertTrue(line.contains("..."), line);
    }

    private static String warningFor(String origin) {
        return warningFor(origin, "");
    }

    private static String warningFor(String origin, String path) {
        return CapturingLoggerFinder.RECORDS.stream()
                .filter(r -> ROUTER_LOGGER.equals(r.logger())
                        && r.level() == System.Logger.Level.WARNING
                        && r.message().contains(origin)
                        && r.message().contains(path))
                .map(CapturingLoggerFinder.Entry::message)
                .findFirst()
                .orElse("");
    }

    @Test
    void theSameOriginGets101() throws Exception {
        int port = start(
                Router.builder().add(WebSocketRoutes.webSocket("/ws", HANDLER)).build());

        assertEquals(101, status(port, "/ws", Map.of("Origin", "http://127.0.0.1:" + port)));
    }

    @Test
    void allowsTheOriginOfATlsTerminatingProxyWhenOnlyHostAndPortAreCompared() throws Exception {
        int port = start(Router.builder()
                .add(WebSocketRoutes.webSocket(
                        "/ws", HANDLER, WebSocketOrigins.sameOrigin().hostAndPortOnly()))
                .build());

        var headers = new LinkedHashMap<String, String>();
        headers.put("Host", "app.example.com");
        headers.put("Origin", "https://app.example.com");
        assertEquals(101, status(port, "/ws", headers));
    }

    @Test
    void anHttpOriginOfTheSameHostGets403OnTlsByDefault() throws Exception {
        int port = start(
                Router.builder().add(WebSocketRoutes.webSocket("/ws", HANDLER)).build(), serverContext);

        assertEquals(403, status(clientContext, port, "/ws", Map.of("Origin", "http://127.0.0.1:" + port)));
        assertEquals(101, status(clientContext, port, "/ws", Map.of("Origin", "https://127.0.0.1:" + port)));
    }

    @Test
    void hostAndPortOnlyGets101ForAnHttpOriginOnTls() throws Exception {
        int port = start(
                Router.builder()
                        .add(WebSocketRoutes.webSocket(
                                "/ws", HANDLER, WebSocketOrigins.sameOrigin().hostAndPortOnly()))
                        .build(),
                serverContext);

        assertEquals(101, status(clientContext, port, "/ws", Map.of("Origin", "http://127.0.0.1:" + port)));
    }

    @Test
    void requireSameSchemeRefusesAnHttpOriginOnTls() throws Exception {
        int port = start(sameSchemeRouter(), serverContext);

        assertEquals(403, status(clientContext, port, "/ws", Map.of("Origin", "http://127.0.0.1:" + port)));
        assertEquals(101, status(clientContext, port, "/ws", Map.of("Origin", "https://127.0.0.1:" + port)));
    }

    @Test
    void requireSameSchemeRefusesAnHttpsOriginOnCleartext() throws Exception {
        int port = start(sameSchemeRouter());

        assertEquals(101, status(port, "/ws", Map.of("Origin", "http://127.0.0.1:" + port)));
        assertEquals(403, status(port, "/ws", Map.of("Origin", "https://127.0.0.1:" + port)));
    }

    @Test
    void aRefusalForTheSchemeSaysSoAndNamesTheSettingThatTurnsTheCheckOff() throws Exception {
        int port = start(Router.builder()
                .add(WebSocketRoutes.webSocket(
                        "/scheme-named",
                        HANDLER,
                        WebSocketOrigins.sameOrigin().requireSameScheme("app.ws.same-scheme")))
                .build());

        String origin = "https://127.0.0.1:" + port;
        assertEquals(403, status(port, "/scheme-named", Map.of("Origin", origin)));
        String warning = warningFor(origin, "/scheme-named");
        assertTrue(
                warning.contains("another scheme than the connection")
                        && warning.contains("app.ws.same-scheme=false compares host and port only"),
                "records=" + CapturingLoggerFinder.RECORDS);
    }

    @Test
    void aRefusalForTheSchemeNamesTheMethodByDefault() throws Exception {
        int port = start(
                Router.builder()
                        .add(WebSocketRoutes.webSocket(
                                "/scheme-defaulted",
                                HANDLER,
                                WebSocketOrigins.sameOrigin().requireSameScheme()))
                        .build(),
                serverContext);

        String origin = "http://127.0.0.1:" + port;
        assertEquals(403, status(clientContext, port, "/scheme-defaulted", Map.of("Origin", origin)));
        assertTrue(
                warningFor(origin, "/scheme-defaulted")
                        .contains("WebSocketOrigins.hostAndPortOnly() compares host and port only"),
                "records=" + CapturingLoggerFinder.RECORDS);
    }

    private static Router sameSchemeRouter() {
        return Router.builder()
                .add(WebSocketRoutes.webSocket(
                        "/ws", HANDLER, WebSocketOrigins.sameOrigin().requireSameScheme()))
                .build();
    }

    @Test
    void aListedOriginGets101() throws Exception {
        int port = start(Router.builder()
                .add(WebSocketRoutes.webSocket("/ws", HANDLER, WebSocketOrigins.parse("http://localhost:5173")))
                .build());

        assertEquals(101, status(port, "/ws", Map.of("Origin", "http://localhost:5173")));
    }

    @Test
    void aRouteOfAGroupFollowsItsOwnPolicy() throws Exception {
        int port = start(Router.builder()
                .group(
                        "/chat",
                        chat -> chat.add(WebSocketRoutes.webSocket(
                                "/ws", HANDLER, WebSocketOrigins.parse("http://localhost:5173"))))
                .build());

        assertEquals(101, status(port, "/chat/ws", Map.of("Origin", "http://localhost:5173")));
        assertEquals(403, status(port, "/chat/ws", Map.of("Origin", "http://evil.example")));
    }

    @Test
    void acceptsAConnectionHeaderListingSeveralTokens() throws Exception {
        int port = start(
                Router.builder().add(WebSocketRoutes.webSocket("/ws", HANDLER)).build());

        var headers = new LinkedHashMap<String, String>();
        headers.put("Connection", "keep-alive, Upgrade");
        headers.put("Upgrade", "WebSocket");
        assertEquals(101, status(port, "/ws", headers));
    }

    @Test
    void aKeyThatIsNot16BytesGets400() throws Exception {
        int port = start(
                Router.builder().add(WebSocketRoutes.webSocket("/ws", HANDLER)).build());

        assertEquals(400, status(port, "/ws", Map.of("Sec-WebSocket-Key", "abc")));
        String fifteenBytes = Base64.getEncoder().encodeToString(new byte[15]);
        assertEquals(400, status(port, "/ws", Map.of("Sec-WebSocket-Key", fifteenBytes)));
    }

    private int start(Router router) {
        return start(router, null);
    }

    private int start(Router router, SSLContext tls) {
        var builder = Server.builder().port(0).handler(router);
        if (tls != null) builder.tls(tls);
        server = builder.build();
        server.start();
        return server.port();
    }

    /** The status of a handshake on {@code path} with {@code headers} over the defaults of {@link RawWebSocket}. */
    private static int status(int port, String path, Map<String, String> headers) throws IOException {
        return status(null, port, path, headers);
    }

    /** {@link #status(int, String, Map)} over TLS when {@code tls} is not {@code null}. */
    private static int status(SSLContext tls, int port, String path, Map<String, String> headers) throws IOException {
        try (var socket = RawWebSocket.open(tls, port, path, headers, 0)) {
            return socket.status();
        }
    }
}
