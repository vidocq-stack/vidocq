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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.ConnectionUpgrade;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.grpc.GrpcRoutes;
import io.vidocq.transport.chappe.tests.log.CapturingLoggerFinder;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.transport.chappe.websocket.WebSocketRoutes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The failure of a gRPC handler over HTTP/2, of a gRPC-Web handler over HTTP/1.1, of the handler of a connection
 * upgrade and of a WebSocket handler is logged as the failure of any other handler: one line at WARNING, its message
 * escaped and cut, the WARNING lines rationed, the stack trace at DEBUG. Each logged a WARNING with its stack trace,
 * once per request a client sent.
 */
@Timeout(60)
class UpgradeAndGrpcWebFailureLogTest {

    /** A message that would break a log line and reach a terminal as a control sequence, were it written raw. */
    private static final String FORGED = "failed on purpose\r\nX-Forged: 1\u009b2J";

    private static final String ESCAPED = "failed on purpose\\r\\nX-Forged: 1\\x9b2J";

    private Server server;

    @BeforeEach
    void setUp() {
        var router = Router.builder()
                .add(GrpcRoutes.grpcWeb("/svc/Method", _ -> {
                    throw new IllegalStateException(FORGED);
                }))
                .add(GrpcRoutes.grpc("/svc/Grpc", _ -> {
                    throw new IllegalStateException(FORGED);
                }))
                .get(
                        "/upgrade",
                        _ -> new ConnectionUpgrade(
                                StatusCode.SWITCHING_PROTOCOLS,
                                Headers.builder()
                                        .add("Upgrade", "echo")
                                        .add("Connection", "Upgrade")
                                        .build(),
                                _ -> {
                                    throw new IllegalStateException(FORGED);
                                }))
                .add(WebSocketRoutes.webSocket("/ws", new WebSocketHandler() {
                    @Override
                    public void onOpen(WebSocket ws, Request handshake) {
                        throw new IllegalStateException(FORGED);
                    }
                }))
                .build();
        server = Server.builder().port(0).handler(router).build();
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void theFailureOfAGrpcWebHandlerIsLoggedInOneEscapedLine() throws IOException {
        send("""
                POST /svc/Method HTTP/1.1\r
                Host: localhost\r
                Content-Type: application/grpc-web\r
                Content-Length: 0\r
                Connection: close\r
                \r
                """);

        assertOneLine(
                "io.vidocq.transport.chappe.grpc.internal.GrpcRoute",
                "The gRPC-Web handler of POST /svc/Method failed");
    }

    @Test
    void theFailureOfAGrpcHandlerOverHttp2IsLoggedInOneEscapedLine() throws IOException {
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(
                    1,
                    true,
                    H2TestConnection.requestHeaders(
                            "POST", "/svc/Grpc", "content-type", "application/grpc", "te", "trailers"));
            h2.flush();
            assertOneLine(
                    "io.vidocq.transport.chappe.grpc.internal.GrpcCallRunner",
                    "The gRPC handler of POST /svc/Grpc failed");
        }
    }

    @Test
    void theFailureOfAnUpgradeHandlerIsLoggedInOneEscapedLine() throws IOException {
        send("GET /upgrade HTTP/1.1\r\nHost: localhost\r\nUpgrade: echo\r\nConnection: Upgrade\r\n\r\n");

        assertOneLine("io.vidocq.transport.chappe.http.HttpConnection", "The upgrade handler of GET /upgrade failed");
    }

    @Test
    void theFailureOfAWebSocketHandlerIsLoggedInOneEscapedLine() throws IOException {
        try (var ws = RawWebSocket.open(server.port(), "/ws", Map.of(), 0)) {
            assertEquals(101, ws.status());
            assertOneLine(
                    "io.vidocq.transport.chappe.websocket.internal.WebSocketConnection",
                    "The WebSocket handler of GET /ws failed");
        }
    }

    /** Sends {@code request} and reads whatever the server answers, up to the end of the connection. */
    private void send(String request) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            socket.getInputStream().readAllBytes();
        }
    }

    /**
     * The failure is at DEBUG with its stack trace, in a line that starts with {@code start}; every WARNING line of it
     * (there is none once the shared ration is spent) is that line, without the stack trace.
     */
    private static void assertOneLine(String logger, String start) {
        var debug = await(logger, start);
        assertNotNull(debug.thrown(), "the stack trace goes to DEBUG");
        assertEquals(FORGED, debug.thrown().getMessage());
        assertClean(debug.message());
        assertTrue(debug.message().contains("java.lang.IllegalStateException: " + ESCAPED), debug.message());

        for (var warning : records(logger, start, System.Logger.Level.WARNING)) {
            assertNull(warning.thrown(), "no stack trace at WARNING");
            assertClean(warning.message());
        }
        var traces = CapturingLoggerFinder.RECORDS.stream()
                .filter(r -> logger.equals(r.logger()) && r.level() == System.Logger.Level.WARNING)
                .filter(r -> r.thrown() != null && FORGED.equals(r.thrown().getMessage()))
                .toList();
        assertTrue(traces.isEmpty(), "a stack trace at WARNING: " + traces);
    }

    private static void assertClean(String line) {
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            assertTrue(
                    c >= 0x20 && c < 0x7F, () -> String.format(Locale.ROOT, "raw char \\u%04x in %s", (int) c, line));
        }
    }

    private static CapturingLoggerFinder.Entry await(String logger, String start) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var found = records(logger, start, System.Logger.Level.DEBUG);
            if (!found.isEmpty()) return found.getFirst();
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        throw new AssertionError("no DEBUG line starting with " + start + " by " + logger);
    }

    private static List<CapturingLoggerFinder.Entry> records(String logger, String start, System.Logger.Level level) {
        return CapturingLoggerFinder.RECORDS.stream()
                .filter(r -> logger.equals(r.logger()) && r.level() == level && r.message() != null)
                .filter(r -> r.message().startsWith(start))
                .toList();
    }
}
