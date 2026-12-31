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
package io.vidocq.runtime.it.foywebsocket;

import io.vidocq.runtime.core.VidocqBootstrap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The assembled runtime with the Foy WebSocket extension, on the module path: a {@code ServerContainer}
 * in the servlet context, an endpoint added by a listener, and the origin policy on both the Foy
 * endpoint and a native Chappe mount, closed by default and opened by {@code vidocq.websocket.allowed-origins}.
 */
class FoyWebSocketModulePathTest {

    private static final String KEY = "vidocq.websocket.allowed-origins";
    private static final String FOY_PATH = "/ws/a/b/c/d/e";
    private static final String NATIVE_PATH = "/native";
    private static final String EVIL = "http://evil.example";
    private static final List<String> KEYS = List.of("vidocq.chappe.listener.default.host",
            "vidocq.chappe.listener.default.port", "vidocq.http.mount.echows.type",
            "vidocq.http.mount.echows.path", "vidocq.http.mount.echows.handler", KEY);

    private VidocqBootstrap bootstrap;
    private int port;

    @AfterEach
    void shutdown() {
        if (bootstrap != null) bootstrap.shutdown();
        KEYS.forEach(System::clearProperty);
    }

    @Test
    void theWebSocketModulesAreInTheBootLayer() {
        assertTrue(FoyWebSocketModulePathTest.class.getModule().isNamed());
        assertTrue(ModuleLayer.boot().findModule("jakarta.websocket").isPresent());
        assertTrue(ModuleLayer.boot().findModule("io.vidocq.jakartaee.foy.websocket").isPresent());
    }

    @Test
    void anEndpointAddedFromAListenerEchoes() throws Exception {
        boot(null);

        assertEquals("echo:hi", echo(FOY_PATH, "hi"));
        assertEquals("native:hi", echo(NATIVE_PATH, "hi"));
    }

    /** In the application's Java module, which neither opens nor exports the endpoint to Foy. */
    @Test
    void anAnnotatedEndpointIsFoundAndCalled() throws Exception {
        boot(null);

        assertEquals("blue:hi", echo("/annotated/blue", "hi"));
    }

    /** An endpoint without a scope is a bean, and each message has a request context of its own. */
    @Test
    void anAnnotatedEndpointIsInjected() throws Exception {
        boot(null);

        assertEquals("hi1", echo("/injected", "hi"));
    }

    /** The application connects to itself with a client endpoint, a bean too, in a module that opens nothing. */
    @Test
    void anAnnotatedClientEndpointConnectsAndIsInjected() throws Exception {
        boot(null);

        assertEquals("relayed blue:hi1", echo("/relay", "hi"));
        assertEquals("relayed blue:ho1", echo("/relay", "ho"));
    }

    @Test
    void anotherOriginIsRefusedUntilConfigured() throws Exception {
        // Default configurator: 403 proves Foy's DefaultConfigurator was found by ServiceLoader, since
        // without it the origin check would be skipped and the handshake would answer 101.
        boot(null);
        assertEquals(403, handshakeStatus(FOY_PATH, EVIL));
        assertEquals(403, handshakeStatus(NATIVE_PATH, EVIL));
        assertEquals(101, handshakeStatus(FOY_PATH, null));
        assertEquals(101, handshakeStatus(NATIVE_PATH, null));
        bootstrap.shutdown();

        // The key reaches Foy through the ServletInitParameters ServiceLoader and Chappe directly.
        boot(EVIL);
        assertEquals(101, handshakeStatus(FOY_PATH, EVIL));
        assertEquals(101, handshakeStatus(NATIVE_PATH, EVIL));
    }

    @Test
    void theRefusalsNameTheKeyTheUserSets() throws Exception {
        List<String> warnings = new CopyOnWriteArrayList<>();
        SimpleFormatter formatter = new SimpleFormatter();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord logRecord) {
                if (Level.WARNING.equals(logRecord.getLevel())) {
                    warnings.add(formatter.formatMessage(logRecord));
                }
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        Logger logger = Logger.getLogger("io.vidocq");
        Level previousLevel = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            boot(null);
            assertEquals(403, handshakeStatus(FOY_PATH, EVIL));
            assertEquals(403, handshakeStatus(NATIVE_PATH, EVIL));
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }

        List<String> refusals = warnings.stream().filter(w -> w.contains(EVIL)).toList();
        assertEquals(2, refusals.size(), warnings.toString());
        for (String refusal : refusals) {
            assertTrue(refusal.contains(KEY), refusal);
            assertFalse(refusal.contains("io.vidocq.foy.websocket.allowed-origins"), refusal);
            assertFalse(refusal.contains("Router.Builder.webSocketOrigins"), refusal);
        }
    }

    @Test
    void anApplicationStopClosesTheConnectionWith1001AndReports1006BeforeTheServerStops() throws Exception {
        EchoEndpoint.reset();
        boot(null);
        try (Socket socket = new Socket(InetAddress.ofLiteral("127.0.0.1"), port)) {
            socket.setSoTimeout(10_000);
            upgrade(socket, FOY_PATH);
            assertTrue(EchoEndpoint.OPENED.get().await(5, TimeUnit.SECONDS), "the endpoint saw the connection open");

            bootstrap.shutdown();

            InputStream in = socket.getInputStream();
            byte[] header = in.readNBytes(2);
            assertEquals(2, header.length, "the client reads a frame, not a dropped connection");
            assertEquals(0x88, header[0] & 0xFF, "a Close frame");
            byte[] payload = in.readNBytes(header[1] & 0x7F);
            assertTrue(payload.length >= 2, "the Close frame carries a code");
            assertEquals(1001, ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF));
            assertTrue(EchoEndpoint.CLOSED.get().await(5, TimeUnit.SECONDS), "the endpoint saw onClose");
            // The stop is a close the container initiates: onClose hears 1006 (Jakarta WebSocket 2.2 §2.1.5).
            assertEquals(List.of(1006), EchoEndpoint.CLOSE_CODES);
        }
        // After the runtime stopped and the client's socket closed: a late onError would show here.
        assertEquals(List.of(), EchoEndpoint.ERRORS);
    }

    @Test
    void aMalformedAllowedOriginStopsTheStart() {
        Throwable failure = assertThrows(Throwable.class, () -> boot("ftp://x"));

        StringBuilder chain = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            chain.append(t.getMessage()).append('\n');
        }
        assertTrue(chain.toString().contains(KEY), chain.toString());
    }

    private void boot(String allowedOrigins) throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        System.setProperty("vidocq.chappe.listener.default.host", "127.0.0.1");
        System.setProperty("vidocq.chappe.listener.default.port", Integer.toString(port));
        System.setProperty("vidocq.http.mount.echows.type", "websocket");
        System.setProperty("vidocq.http.mount.echows.path", NATIVE_PATH);
        System.setProperty("vidocq.http.mount.echows.handler", NativeEchoHandler.class.getName());
        if (allowedOrigins != null) System.setProperty(KEY, allowedOrigins);
        bootstrap = VidocqBootstrap.create().configure().start();
    }

    private String echo(String path, String message) throws Exception {
        CompletableFuture<String> received = new CompletableFuture<>();
        WebSocket client = HttpClient.newHttpClient().newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .buildAsync(URI.create("ws://127.0.0.1:" + port + path), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket ws) {
                        ws.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                        received.complete(data.toString());
                        return null;
                    }
                })
                .get(5, TimeUnit.SECONDS);
        client.sendText(message, true).get(5, TimeUnit.SECONDS);
        String answer = received.get(5, TimeUnit.SECONDS);
        client.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(5, TimeUnit.SECONDS);
        return answer;
    }

    /** The bytes of an HTTP/1.1 WebSocket upgrade request, with an {@code Origin} header when given. */
    private byte[] upgradeRequest(String path, String origin) {
        String key = Base64.getEncoder().encodeToString(new byte[16]);
        StringBuilder request = new StringBuilder("GET " + path + " HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n");
        if (origin != null) request.append("Origin: ").append(origin).append("\r\n");
        request.append("\r\n");
        return request.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** Sends an upgrade request and reads the response head, which must be a 101. */
    private void upgrade(Socket socket, String path) throws IOException {
        socket.getOutputStream().write(upgradeRequest(path, null));
        socket.getOutputStream().flush();
        InputStream in = socket.getInputStream();
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int b = in.read();
            assertTrue(b >= 0, "the response head ended early: " + head);
            head.append((char) b);
        }
        assertTrue(head.toString().startsWith("HTTP/1.1 101"), head.toString());
    }

    /** A hand-written HTTP/1.1 upgrade request; the status code of the first response line. */
    private int handshakeStatus(String path, String origin) throws IOException {
        try (Socket socket = new Socket(InetAddress.ofLiteral("127.0.0.1"), port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(upgradeRequest(path, origin));
            socket.getOutputStream().flush();
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            return Integer.parseInt(in.readLine().split(" ", -1)[1]);
        }
    }
}
