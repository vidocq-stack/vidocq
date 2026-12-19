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

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The assembled runtime behind a reverse proxy that ends TLS (Vidocq/vidocq#884), for WebSocket: the test is the
 * proxy, connecting from {@code 127.0.0.1} over plain HTTP with a {@code Forwarded} header. With
 * {@code vidocq.http.proxy.trusted}, an open Foy session (its remote address, {@code isSecure()}, its request URI) and
 * an open Chappe WebSocket (its remote address, {@code isSecure()}) report the client the proxy saw, as the handshake
 * request does, and the same-origin check of the handshake compares the origin with the forwarded host; without it,
 * or from a peer that is not a trusted proxy, they report the connection.
 */
class FoyWebSocketForwardedTest {

    private static final String FORWARDED = "Forwarded";
    private static final String BY_THE_PROXY = "for=203.0.113.9;proto=https;host=shop.example";
    private static final String NATIVE_VIEW_PATH = "/native-view";
    private static final String FOY_ECHO_PATH = "/ws/a/b/c/d/e";
    private static final String NATIVE_ECHO_PATH = "/native";
    private static final String PUBLIC_ORIGIN = "https://shop.example";
    private static final String TRUSTED = "vidocq.http.proxy.trusted";
    private static final String SAME_SCHEME = "vidocq.websocket.require-same-scheme";

    private final List<String> keys = new ArrayList<>();
    private VidocqBootstrap bootstrap;
    private int port;

    @AfterEach
    void shutdown() {
        if (bootstrap != null) bootstrap.shutdown();
        keys.forEach(System::clearProperty);
    }

    @Test
    void anOpenSessionSeesTheClientTheTrustedProxySaw() throws Exception {
        boot("127.0.0.1");

        assertEquals("203.0.113.9|true|wss://shop.example/view",
                firstText(EndpointRegistrar.VIEW_PATH, FORWARDED, BY_THE_PROXY));
        assertEquals("203.0.113.9|true", firstText(NATIVE_VIEW_PATH, FORWARDED, BY_THE_PROXY));
        assertEquals("203.0.113.9|false|ws://shop.example:8080/view", firstText(EndpointRegistrar.VIEW_PATH,
                FORWARDED, "for=203.0.113.9;proto=http;host=\"shop.example:8080\""));
    }

    @Test
    void anOpenSessionSeesTheConnectionWithoutATrustedProxy() throws Exception {
        boot(null);
        assertEquals("127.0.0.1|false|ws://127.0.0.1:" + port + "/view",
                firstText(EndpointRegistrar.VIEW_PATH, FORWARDED, BY_THE_PROXY));
        assertEquals("127.0.0.1|false", firstText(NATIVE_VIEW_PATH, FORWARDED, BY_THE_PROXY));
        bootstrap.shutdown();

        boot("10.0.0.0/8");
        assertEquals("127.0.0.1|false|ws://127.0.0.1:" + port + "/view",
                firstText(EndpointRegistrar.VIEW_PATH, FORWARDED, BY_THE_PROXY));
        assertEquals("127.0.0.1|false", firstText(NATIVE_VIEW_PATH, FORWARDED, BY_THE_PROXY));
    }

    @Test
    void theSameOriginCheckComparesTheOriginWithTheForwardedHost() throws Exception {
        boot("127.0.0.1");

        for (String path : List.of(FOY_ECHO_PATH, NATIVE_ECHO_PATH)) {
            assertEquals(101, handshakeStatus(path, "Origin", PUBLIC_ORIGIN, FORWARDED, BY_THE_PROXY), path);
            // The listener's own address is not the host the client asked the proxy for.
            assertEquals(403, handshakeStatus(path, "Origin", "http://127.0.0.1:" + port, FORWARDED, BY_THE_PROXY),
                    path);
        }
    }

    @Test
    void theSameOriginCheckIgnoresTheHeadersOfAPeerThatIsNotATrustedProxy() throws Exception {
        boot("10.0.0.0/8");

        for (String path : List.of(FOY_ECHO_PATH, NATIVE_ECHO_PATH)) {
            assertEquals(403, handshakeStatus(path, "Origin", PUBLIC_ORIGIN, FORWARDED, BY_THE_PROXY), path);
            assertEquals(101, handshakeStatus(path, "Origin", "http://127.0.0.1:" + port, FORWARDED, BY_THE_PROXY),
                    path);
        }
    }

    /**
     * By default the server's own origin must have the scheme the trusted proxy forwards: an {@code http://} page of
     * the host that the proxy serves over HTTPS is refused, the {@code https://} one opens (the portless forwarded
     * host standing for 443), on Foy and on the native routes alike.
     */
    @Test
    void anHttpPageOfTheProxiedHttpsSiteIsRefusedByDefault() throws Exception {
        boot("127.0.0.1");

        for (String path : List.of(FOY_ECHO_PATH, NATIVE_ECHO_PATH)) {
            assertEquals(403, handshakeStatus(path, "Origin", "http://shop.example", FORWARDED, BY_THE_PROXY), path);
            assertEquals(101, handshakeStatus(path, "Origin", PUBLIC_ORIGIN, FORWARDED, BY_THE_PROXY), path);
        }
    }

    /**
     * {@code vidocq.websocket.require-same-scheme=false} compares host and port only: the {@code http://} page of
     * the proxied HTTPS site opens, on Foy and on the native routes alike.
     */
    @Test
    void theSameSchemeKeyFalseLetsAnHttpPageOfTheProxiedHttpsSiteOpen() throws Exception {
        set(SAME_SCHEME, "false");
        boot("127.0.0.1");

        for (String path : List.of(FOY_ECHO_PATH, NATIVE_ECHO_PATH)) {
            assertEquals(101, handshakeStatus(path, "Origin", "http://shop.example", FORWARDED, BY_THE_PROXY), path);
            assertEquals(101, handshakeStatus(path, "Origin", PUBLIC_ORIGIN, FORWARDED, BY_THE_PROXY), path);
        }
    }

    /** Boots the application on plain HTTP, trusting {@code trusted} when not {@code null}. */
    private void boot(String trusted) throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        set("vidocq.chappe.listener.default.host", "127.0.0.1");
        set("vidocq.chappe.listener.default.port", Integer.toString(port));
        set("vidocq.http.mount.echows.type", "websocket");
        set("vidocq.http.mount.echows.path", NATIVE_ECHO_PATH);
        set("vidocq.http.mount.echows.handler", NativeEchoHandler.class.getName());
        set("vidocq.http.mount.viewws.type", "websocket");
        set("vidocq.http.mount.viewws.path", NATIVE_VIEW_PATH);
        set("vidocq.http.mount.viewws.handler", NativeViewHandler.class.getName());
        if (trusted == null) {
            System.clearProperty(TRUSTED);
        } else {
            set(TRUSTED, trusted);
        }
        bootstrap = VidocqBootstrap.create().configure().start();
    }

    private void set(String key, String value) {
        System.setProperty(key, value);
        keys.add(key);
    }

    /** The bytes of an HTTP/1.1 WebSocket upgrade request, with {@code headers} as name and value pairs. */
    private byte[] upgradeRequest(String path, String... headers) {
        String key = Base64.getEncoder().encodeToString(new byte[16]);
        StringBuilder request = new StringBuilder("GET " + path + " HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n");
        for (int i = 0; i < headers.length; i += 2) {
            request.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
        }
        request.append("\r\n");
        return request.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** The response head of an upgrade request. */
    private static String readHead(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int b = in.read();
            assertTrue(b >= 0, "the response head ended early: " + head);
            head.append((char) b);
        }
        return head.toString();
    }

    /** The status code of the response to an upgrade request. */
    private int handshakeStatus(String path, String... headers) throws IOException {
        try (Socket socket = new Socket(InetAddress.ofLiteral("127.0.0.1"), port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(upgradeRequest(path, headers));
            socket.getOutputStream().flush();
            String head = readHead(socket.getInputStream());
            return Integer.parseInt(head.substring("HTTP/1.1 ".length(), "HTTP/1.1 ".length() + 3));
        }
    }

    /** Opens a connection and reads the first message the server sends, a text frame. */
    private String firstText(String path, String... headers) throws IOException {
        try (Socket socket = new Socket(InetAddress.ofLiteral("127.0.0.1"), port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(upgradeRequest(path, headers));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            String head = readHead(in);
            assertTrue(head.startsWith("HTTP/1.1 101"), head);
            byte[] frame = in.readNBytes(2);
            assertEquals(2, frame.length, "a frame, not the end of the connection");
            assertEquals(0x81, frame[0] & 0xFF, "a whole text frame");
            int length = frame[1] & 0x7F;
            if (length == 126) {
                byte[] extended = in.readNBytes(2);
                length = ((extended[0] & 0xFF) << 8) | (extended[1] & 0xFF);
            }
            return new String(in.readNBytes(length), StandardCharsets.UTF_8);
        }
    }
}
