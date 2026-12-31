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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.tests.log.CapturingLoggerFinder;
import io.vidocq.transport.chappe.websocket.CloseCodes;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketClient;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.transport.chappe.websocket.WebSocketRoutes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Chappe's WebSocket client with Chappe's server, in clear and over TLS. */
@Timeout(60)
class WebSocketClientRoundTripTest {

    private static final int MIB = 1024 * 1024;

    private static SSLContext serverContext;
    private static SSLContext clientContext;
    private static KeyStore trustServer;

    /** What the server's handler was told of the end of its session. */
    private final CompletableFuture<Integer> serverClosed = new CompletableFuture<>();

    private Server server;

    /** The certificate of the server names 127.0.0.1, and nothing else. */
    @BeforeAll
    static void tls() throws Exception {
        KeyStore serverKeys = TlsFixtures.selfSigned("server", "CN=elsewhere", "ip:127.0.0.1");
        trustServer = TlsFixtures.trustStore(TlsFixtures.certificate(serverKeys, "server"));
        serverContext = TlsFixtures.context(serverKeys, trustServer);
        clientContext = TlsFixtures.context(null, trustServer);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop();
    }

    private URI start(boolean tls, String pathAndQuery) {
        var builder = Server.builder()
                .port(0)
                .handler(Router.builder()
                        .add(WebSocketRoutes.webSocket("/echo/{room}", new Echo()))
                        .build());
        if (tls) builder.tls(serverContext);
        server = builder.build();
        server.start();
        return URI.create((tls ? "wss" : "ws") + "://127.0.0.1:" + server.port() + pathAndQuery);
    }

    private final class Echo implements WebSocketHandler {
        @Override
        public void onOpen(WebSocket ws, Request handshake) throws Exception {
            ws.maxMessageSize(4 * MIB);
            ws.sendText("room " + handshake.pathParams().get("room"));
        }

        @Override
        public void onText(WebSocket ws, String message) throws Exception {
            if (message.equals("leave")) ws.close(CloseCodes.GOING_AWAY, "left");
            else ws.sendText(message);
        }

        @Override
        public void onBinary(WebSocket ws, ByteBuffer data) throws Exception {
            ws.sendBinary(data);
        }

        @Override
        public void onClose(WebSocket ws, int code, String reason) {
            serverClosed.complete(code);
        }
    }

    /** Hands the messages of a client over to the test. */
    private static final class Inbox implements WebSocketHandler {
        final LinkedBlockingQueue<Object> events = new LinkedBlockingQueue<>();

        @Override
        public void onOpen(WebSocket ws, Request handshake) {
            ws.maxMessageSize(4 * MIB);
        }

        @Override
        public void onText(WebSocket ws, String message) {
            events.add(message);
        }

        @Override
        public void onBinary(WebSocket ws, ByteBuffer data) {
            var copy = new byte[data.remaining()];
            data.get(copy);
            events.add(copy);
        }

        @Override
        public void onPong(WebSocket ws, ByteBuffer payload) {
            events.add("pong " + payload.remaining());
        }

        @Override
        public void onClose(WebSocket ws, int code, String reason) {
            events.add("close " + code + " " + reason);
        }

        Object next() throws InterruptedException {
            return events.poll(30, TimeUnit.SECONDS);
        }
    }

    private static WebSocketClient client(URI uri) {
        return WebSocketClient.builder(uri).sslContext(clientContext).build();
    }

    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void messagesOfEverySizeGoBothWays(boolean tls) throws Exception {
        var inbox = new Inbox();
        var ws = client(start(tls, "/echo/7")).connect(inbox);

        assertEquals(tls, ws.isSecure());
        assertEquals("room 7", inbox.next());
        for (int size : new int[] {0, 1, 125, 126, 16_384, 65_535, 65_536, 3 * MIB + 5}) {
            var payload = new byte[size];
            for (int i = 0; i < size; i++) payload[i] = (byte) (i * 31 + 7);
            ws.sendBinary(ByteBuffer.wrap(payload));
            assertArrayEquals(payload, (byte[]) inbox.next(), size + " bytes");
        }
        ws.sendText("\u00e9t\u00e9 \ud83c\udf1e");
        assertEquals("\u00e9t\u00e9 \ud83c\udf1e", inbox.next());
        ws.sendPing(ByteBuffer.allocate(9));
        assertEquals("pong 9", inbox.next());

        ws.close();

        assertEquals("close 1000 ", inbox.next());
        assertEquals(CloseCodes.NORMAL_CLOSURE, serverClosed.get(30, TimeUnit.SECONDS));
    }

    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void theServerMayCloseFirst(boolean tls) throws Exception {
        var inbox = new Inbox();
        var ws = client(start(tls, "/echo/7")).connect(inbox);
        assertEquals("room 7", inbox.next());

        ws.sendText("leave");

        assertEquals("close 1001 left", inbox.next());
        assertFalse(ws.isOpen());
        assertThrows(IOException.class, () -> ws.sendText("late"));
    }

    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void anAbortIsAnAbnormalEndOnBothSides(boolean tls) throws Exception {
        var inbox = new Inbox();
        var ws = client(start(tls, "/echo/7")).connect(inbox);
        assertEquals("room 7", inbox.next());

        ws.abort();

        assertEquals("close 1006 ", inbox.next());
        assertEquals(CloseCodes.ABNORMAL_CLOSURE, serverClosed.get(30, TimeUnit.SECONDS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TLSv1.2", "TLSv1.3"})
    void eitherVersionOfTlsWorks(String protocol) throws Exception {
        var uri = start(true, "/echo/7");
        var context = SSLContext.getInstance(protocol);
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trustServer);
        context.init(null, trust.getTrustManagers(), null);
        var inbox = new Inbox();

        var ws = WebSocketClient.builder(uri).sslContext(context).build().connect(inbox);

        assertEquals("room 7", inbox.next());
        ws.sendText("hi");
        assertEquals("hi", inbox.next());
        ws.close();
        assertEquals("close 1000 ", inbox.next());
    }

    /** The certificate is trusted, and names another host than the one the URI asks for. */
    @Test
    void aCertificateForAnotherHostIsRefused() {
        var uri = start(true, "/echo/7");
        var client = client(URI.create("wss://localhost:" + uri.getPort() + "/echo/7"));
        var inbox = new Inbox();

        var refused = assertThrows(IOException.class, () -> client.connect(inbox));

        assertInstanceOf(SSLException.class, refused);
        assertFalse(serverClosed.isDone(), "no session was opened");
    }

    /** Without a context, the JVM's default one: it does not know the certificate of this test. */
    @Test
    void aCertificateNobodyTrustsIsRefusedByDefault() {
        var client = WebSocketClient.builder(start(true, "/echo/7")).build();
        var inbox = new Inbox();

        assertInstanceOf(SSLException.class, assertThrows(IOException.class, () -> client.connect(inbox)));
    }

    /** A {@code wss} URI never goes out in clear, whatever the server speaks. */
    @Test
    void aServerWithoutTlsIsRefusedByAWssUri() {
        var clear = start(false, "/echo/7");
        var client = client(URI.create("wss://127.0.0.1:" + clear.getPort() + "/echo/7"));
        var inbox = new Inbox();

        assertThrows(IOException.class, () -> client.connect(inbox));
        assertFalse(serverClosed.isDone(), "no session was opened");
    }

    /** The deadline of the handshake covers TLS: a server that accepts and says nothing is left. */
    @Test
    void aServerSilentOnTlsIsCutAtTheDeadline() throws Exception {
        try (var silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            var client = WebSocketClient.builder(URI.create("wss://127.0.0.1:" + silent.getLocalPort() + "/"))
                    .sslContext(clientContext)
                    .handshakeTimeout(Duration.ofMillis(300))
                    .build();
            var inbox = new Inbox();

            assertThrows(SocketTimeoutException.class, () -> client.connect(inbox));
        }
    }

    @Test
    void aRouteThatDoesNotExistIsARefusal() {
        var client = client(start(false, "/nowhere"));
        var inbox = new Inbox();

        var refused = assertThrows(IOException.class, () -> client.connect(inbox));

        assertTrue(refused.getMessage().contains("404"), refused.getMessage());
    }

    /** The path and the query of a client's URI may hold a token: the log names the server alone. */
    @Test
    void theLogOfAFailedHandlerNamesNeitherPathNorQuery() throws Exception {
        var uri = start(false, "/echo/path-secret?token=query-secret");
        var closed = new CompletableFuture<Integer>();
        client(uri).connect(new WebSocketHandler() {
            @Override
            public void onText(WebSocket ws, String message) {
                throw new IllegalStateException("client-handler-boom");
            }

            @Override
            public void onClose(WebSocket ws, int code, String reason) {
                closed.complete(code);
            }
        });

        assertEquals(CloseCodes.INTERNAL_ERROR, closed.get(30, TimeUnit.SECONDS));
        var lines = CapturingLoggerFinder.RECORDS.stream()
                .map(CapturingLoggerFinder.Entry::message)
                .filter(message -> message != null && message.contains("client-handler-boom"))
                .toList();
        assertFalse(lines.isEmpty(), "the failure is logged");
        for (String line : lines) {
            assertTrue(line.contains("ws://127.0.0.1:" + uri.getPort()), line);
            assertFalse(line.contains("secret"), line);
        }
    }
}
