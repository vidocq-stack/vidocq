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
package io.vidocq.transport.chappe.websocket;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Request;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The WebSocket client against servers that answer right, wrong, slowly or not at all. */
@Timeout(60)
class WebSocketClientTest {

    /** Records what the connection tells its handler. */
    private static final class Recorder implements WebSocketHandler {
        final LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        final AtomicReference<Request> handshake = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();

        @Override
        public void onOpen(WebSocket ws, Request request) {
            handshake.set(request);
            events.add("open");
        }

        @Override
        public void onHandshakeFailed(Throwable cause) {
            error.set(cause);
            events.add("handshake failed");
        }

        @Override
        public void onText(WebSocket ws, String message) {
            events.add(message);
        }

        @Override
        public void onError(WebSocket ws, Throwable cause) {
            error.set(cause);
        }

        @Override
        public void onClose(WebSocket ws, int code, String reason) {
            events.add("close " + code + " " + reason);
        }

        String next() throws InterruptedException {
            return events.poll(30, TimeUnit.SECONDS);
        }
    }

    @Test
    void aMessageGoesBothWaysAndTheServerClosesTheConnection() throws Exception {
        var request = new CompletableFuture<String>();
        try (var server = new ScriptedServer(peer -> {
            request.complete(peer.accept("Sec-WebSocket-Protocol: v1\r\n"));
            assertArrayEquals(bytes("hi"), peer.readFrame(0x81));
            peer.write(0x81, 5, 'h', 'e', 'l', 'l', 'o');
            assertArrayEquals(new byte[] {0x03, (byte) 0xE8, 'b', 'y', 'e'}, peer.readFrame(0x88));
            peer.write(0x88, 2, 0x03, 0xE8);
        })) {
            var recorder = new Recorder();
            var client = WebSocketClient.builder(server.uri("/room?token=t"))
                    .header("X-Trace", "7")
                    .subprotocols("v2", "v1")
                    .build();

            var ws = client.connect(recorder);

            assertEquals("open", recorder.next());
            assertEquals("v1", ws.subprotocol());
            assertFalse(ws.isSecure());
            assertEquals(server.uri("").getPort(), ws.remoteAddress().getPort());
            ws.sendText("hi");
            assertEquals("hello", recorder.next());
            ws.close(CloseCodes.NORMAL_CLOSURE, "bye");
            assertEquals("close 1000 ", recorder.next());
            assertNull(recorder.error.get());
            server.awaitScript();

            assertTrue(request.join().startsWith("GET /room?token=t HTTP/1.1\r\n"), request.join());
            assertTrue(request.join().contains("X-Trace: 7\r\n"), request.join());
            var seen = recorder.handshake.get();
            assertEquals("/room", seen.path());
            assertEquals("token=t", seen.query());
            assertEquals("t", seen.queryParam("token").orElseThrow());
            assertEquals(server.uri("/room?token=t"), seen.uri());
            assertEquals("7", seen.headers().firstOrNull("X-Trace"));
            assertEquals("ws", seen.scheme());
        }
    }

    /** RFC 6455 §7.1.1: the server closes TCP first, so that it, not the client, holds no lingering state. */
    @Test
    void theClientWaitsForTheServerToCloseTheConnection() throws Exception {
        var closed = new CountDownLatch(1);
        try (var server = new ScriptedServer(peer -> {
            peer.accept("");
            peer.write(0x88, 2, 0x03, 0xE8);
            peer.readFrame(0x88);
            assertTrue(closed.await(30, TimeUnit.SECONDS), "the handler hears of the close at once");
            // The client's end is still open: it reads what comes, and has sent nothing more, not even its FIN.
            peer.socket().setSoTimeout(300);
            var in = peer.in();
            assertThrows(SocketTimeoutException.class, in::read);
        })) {
            WebSocketClient.builder(server.uri("/")).build().connect(new WebSocketHandler() {
                @Override
                public void onClose(WebSocket ws, int code, String reason) {
                    closed.countDown();
                }
            });
            server.awaitScript();
        }
    }

    /** The first frames may come in the same packet as the answer to the handshake. */
    @Test
    void aFrameSentWithTheAnswerIsNotLost() throws Exception {
        try (var server = new ScriptedServer(peer -> {
            String accept = io.vidocq.transport.chappe.websocket.internal.WebSocketHandshake.computeAccept(
                    ScriptedServer.Peer.header(peer.readRequest(), "Sec-WebSocket-Key"));
            peer.write("HTTP/1.1 101 OK\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept
                    + "\r\n\r\n\u0081\u0002hi\u0088\u0000");
            assertEquals(2, peer.readFrame(0x88).length);
        })) {
            var recorder = new Recorder();
            WebSocketClient.builder(server.uri("/")).build().connect(recorder);

            assertEquals("open", recorder.next());
            assertEquals("hi", recorder.next());
            assertEquals("close 1005 ", recorder.next());
            server.awaitScript();
        }
    }

    @Test
    void aMaskedFrameOfTheServerEndsTheSessionWith1002() throws Exception {
        try (var server = new ScriptedServer(peer -> {
            peer.accept("");
            peer.write(0x81, 0x80 | 1, 1, 2, 3, 4, 'x');
            byte[] close = peer.readFrame(0x88);
            assertEquals(1002, closeCode(close));
        })) {
            var recorder = new Recorder();
            WebSocketClient.builder(server.uri("/")).build().connect(recorder);

            assertEquals("open", recorder.next());
            assertTrue(recorder.next().startsWith("close 1002 "));
            server.awaitScript();
        }
    }

    @Test
    void theHooksSeeTheRequestAndTheAnswer() throws Exception {
        try (var server = new ScriptedServer(peer -> {
            String request = peer.accept("X-Served-By: b\r\n");
            assertTrue(request.contains("Authorization: Bearer t\r\n"), request);
        })) {
            var answer = new AtomicReference<String>();
            WebSocketClient.builder(server.uri("/"))
                    .onRequest(headers -> {
                        var all = Headers.builder().add("Authorization", "Bearer t");
                        headers.forEach(h -> all.add(h.name(), h.value()));
                        return all.build();
                    })
                    .onResponse(
                            (status, headers) -> answer.set(status.code() + " " + headers.firstOrNull("X-Served-By")))
                    .build()
                    .connect(new Recorder());

            assertEquals("101 b", answer.get());
            server.awaitScript();
        }
    }

    /** The hook sees a refusal too, whose headers may say how to authenticate. */
    @Test
    void aRefusalIsAnIOExceptionAndClosesTheSocket() throws Exception {
        try (var server = new ScriptedServer(peer -> {
            peer.readRequest();
            peer.write("HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Bearer\r\nContent-Length: 0\r\n\r\n");
            assertTrue(peer.clientLeft(), "the client closed the connection");
        })) {
            var recorder = new Recorder();
            var answer = new AtomicReference<String>();
            var client = WebSocketClient.builder(server.uri("/secret?token=secret"))
                    .onResponse((status, headers) ->
                            answer.set(status.code() + " " + headers.firstOrNull("WWW-Authenticate")))
                    .build();

            var refused = assertThrows(WebSocketRefusedException.class, () -> client.connect(recorder));

            assertEquals(401, refused.status());
            assertTrue(refused.getMessage().contains("401"), refused.getMessage());
            assertFalse(refused.getMessage().contains("secret"), refused.getMessage());
            assertEquals("401 Bearer", answer.get());
            assertEquals("handshake failed", recorder.next());
            assertSame(refused, recorder.error.get());
            server.awaitScript();
        }
    }

    @Test
    void aWrongAcceptClosesTheSocket() throws Exception {
        try (var server = new ScriptedServer(peer -> {
            peer.readRequest();
            peer.write("""
                    HTTP/1.1 101 OK\r
                    Upgrade: websocket\r
                    Connection: Upgrade\r
                    Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r
                    \r
                    """);
            assertTrue(peer.clientLeft(), "the client closed the connection");
        })) {
            var client = WebSocketClient.builder(server.uri("/")).build();

            var handler = new Recorder();
            assertThrows(IOException.class, () -> client.connect(handler));
            server.awaitScript();
        }
    }

    @Test
    void aHookThatFailsClosesTheSocket() throws Exception {
        try (var server = new ScriptedServer(peer -> {
            peer.accept("");
            assertTrue(peer.clientLeft(), "the client closed the connection");
        })) {
            var recorder = new Recorder();
            var boom = new IllegalStateException("boom");
            var client = WebSocketClient.builder(server.uri("/"))
                    .onResponse((status, headers) -> {
                        throw boom;
                    })
                    .build();

            assertSame(boom, assertThrows(IllegalStateException.class, () -> client.connect(recorder)));
            assertEquals("handshake failed", recorder.next());
            server.awaitScript();
        }
    }

    /** One byte now and then is progress for a socket's own timeout: the deadline covers the whole answer. */
    @Test
    void aServerThatTricklesItsAnswerIsCutAtTheDeadline() throws Exception {
        try (var server = new ScriptedServer(peer -> {
            peer.readRequest();
            peer.write("HTTP/1.1 101 OK\r\n");
            assertThrows(IOException.class, () -> peer.writeForEver("A", Duration.ofMillis(20)));
        })) {
            var client = WebSocketClient.builder(server.uri("/"))
                    .handshakeTimeout(Duration.ofMillis(300))
                    .build();

            var handler = new Recorder();
            var timeout = assertThrows(SocketTimeoutException.class, () -> client.connect(handler));

            assertTrue(timeout.getMessage().contains("300 ms"), timeout.getMessage());
            server.awaitScript();
        }
    }

    @Test
    void anEndlessHeadIsRefused() throws Exception {
        try (var server = new ScriptedServer(peer -> {
            peer.readRequest();
            peer.write("HTTP/1.1 101 OK\r\n");
            String fields = "A: b\r\n".repeat(100);
            assertThrows(IOException.class, () -> peer.writeForEver(fields, Duration.ZERO));
        })) {
            var client = WebSocketClient.builder(server.uri("/")).build();

            var handler = new Recorder();
            var refused = assertThrows(IOException.class, () -> client.connect(handler));

            assertTrue(refused.getMessage().contains("16384"), refused.getMessage());
            server.awaitScript();
        }
    }

    @Test
    void nobodyListening() throws Exception {
        URI uri;
        try (var server = new ScriptedServer(_ -> {})) {
            uri = server.uri("/secret");
        }
        var recorder = new Recorder();
        var client = WebSocketClient.builder(uri).build();

        var refused = assertThrows(IOException.class, () -> client.connect(recorder));

        assertFalse(String.valueOf(refused.getMessage()).contains("secret"), refused.getMessage());
        assertEquals("handshake failed", recorder.next());
    }

    /** A connection whose handler refuses to open is closed with 1011, as on a server. */
    @Test
    void anOnOpenThatFailsClosesTheConnection() throws Exception {
        try (var server = new ScriptedServer(peer -> {
            peer.accept("");
            byte[] close = peer.readFrame(0x88);
            assertEquals(1011, closeCode(close));
        })) {
            var error = new CompletableFuture<Throwable>();
            WebSocketClient.builder(server.uri("/")).build().connect(new WebSocketHandler() {
                @Override
                public void onOpen(WebSocket ws, Request handshake) {
                    throw new IllegalStateException("no");
                }

                @Override
                public void onError(WebSocket ws, Throwable cause) {
                    error.complete(cause);
                }
            });

            assertInstanceOf(IllegalStateException.class, error.get(30, TimeUnit.SECONDS));
            server.awaitScript();
        }
    }

    @Test
    void anAbortEndsTheConnectionAtOnce() throws Exception {
        try (var server = new ScriptedServer(peer -> {
            peer.accept("");
            assertTrue(peer.clientLeft(), "the client closed the connection");
        })) {
            var recorder = new Recorder();
            var ws = WebSocketClient.builder(server.uri("/")).build().connect(recorder);

            ws.abort();

            assertEquals("open", recorder.next());
            assertEquals("close 1006 ", recorder.next());
            server.awaitScript();
        }
    }

    @Test
    void aBuilderRefusesWhatCannotWork() {
        var uri = URI.create("ws://localhost/");
        var http = URI.create("http://localhost/");
        assertThrows(IllegalArgumentException.class, () -> WebSocketClient.builder(http));
        var builder = WebSocketClient.builder(uri);
        assertThrows(IllegalArgumentException.class, () -> builder.header("Host", "other"));
        assertThrows(IllegalArgumentException.class, () -> builder.header("X-A", "a\r\nX-B: b"));
        assertThrows(IllegalArgumentException.class, () -> builder.header("Sec-WebSocket-Protocol", "v1"));
        assertThrows(IllegalArgumentException.class, () -> builder.subprotocols("a b"));
        assertThrows(IllegalArgumentException.class, () -> builder.subprotocols("a", "a"));
        assertThrows(IllegalArgumentException.class, () -> builder.connectTimeout(Duration.ZERO));
        var negative = Duration.ofSeconds(-1);
        assertThrows(IllegalArgumentException.class, () -> builder.handshakeTimeout(negative));
    }

    private static int closeCode(byte[] closePayload) {
        return ByteBuffer.wrap(closePayload).getShort() & 0xFFFF;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
