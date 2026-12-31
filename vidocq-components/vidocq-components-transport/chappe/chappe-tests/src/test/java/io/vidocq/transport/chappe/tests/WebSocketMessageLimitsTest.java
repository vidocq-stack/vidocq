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

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.websocket.CloseCodes;
import io.vidocq.transport.chappe.websocket.WebSocket;
import io.vidocq.transport.chappe.websocket.WebSocketHandler;
import io.vidocq.transport.chappe.websocket.WebSocketRoutes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What a WebSocket peer can make the server hold (BUG-20261203-20): a message is refused from the
 * header of the frame that takes it past the connection's limit, before any of that frame's payload,
 * and a frame whose payload stops arriving ends the session after {@code readTimeout}. A session idle
 * between two frames is not cut, and a message within a limit the handler raised arrives whole.
 */
class WebSocketMessageLimitsTest {

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(1);

    private static final byte[] MASK = {0x11, 0x22, 0x33, 0x44};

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
    void aMessageOverTheDefaultLimitIsRefusedFromItsHeader() throws Exception {
        int port = start(new Receiver(0));

        try (var peer = RawWebSocket.open(port, "/ws", Map.of(), 0)) {
            peer.sendRaw(headerAndMask(true, 0x2, WebSocket.DEFAULT_MAX_MESSAGE_SIZE + 1L));

            var answer = peer.readFrame();
            assertEquals(0x8, answer.opcode(), "a Close frame, sent before any payload arrived");
            assertEquals(CloseCodes.MESSAGE_TOO_BIG, answer.closeCode());
        }
    }

    @Test
    void aMessageAtTheDefaultLimitIsDelivered() throws Exception {
        var receiver = new Receiver(0);
        int port = start(receiver);
        var message = pattern(WebSocket.DEFAULT_MAX_MESSAGE_SIZE);

        try (var peer = RawWebSocket.open(port, "/ws", Map.of(), 0)) {
            peer.sendMasked(0x2, message);

            assertArrayEquals(message, receiver.binary.get(5, SECONDS));
        }
    }

    @Test
    void aLimitTheHandlerRaisesLetsALargerMessageThrough() throws Exception {
        var receiver = new Receiver(8 * 1024 * 1024);
        int port = start(receiver);
        var message = pattern(6 * 1024 * 1024 + 3);

        try (var peer = RawWebSocket.open(port, "/ws", Map.of(), 0)) {
            peer.sendMasked(0x2, message);

            assertArrayEquals(message, receiver.binary.get(10, SECONDS));
            assertEquals(8 * 1024 * 1024, receiver.limitSeen);
        }
    }

    @Test
    void aFragmentedMessageIsRefusedFromTheHeaderOfTheFragmentPastTheLimit() throws Exception {
        int port = start(new Receiver(1000));

        try (var peer = RawWebSocket.open(port, "/ws", Map.of(), 0)) {
            peer.sendMasked(false, 0x2, pattern(600));
            peer.sendRaw(headerAndMask(true, 0x0, 401));

            var answer = peer.readFrame();
            assertEquals(0x8, answer.opcode(), "a Close frame, sent before the last fragment's payload");
            assertEquals(CloseCodes.MESSAGE_TOO_BIG, answer.closeCode());
        }
    }

    @Test
    void aFragmentedMessageAtTheLimitIsDeliveredWhole() throws Exception {
        var receiver = new Receiver(1000);
        int port = start(receiver);
        var message = "é".repeat(500).getBytes(StandardCharsets.UTF_8); // 1000 bytes

        try (var peer = RawWebSocket.open(port, "/ws", Map.of(), 0)) {
            peer.sendMasked(false, 0x1, Arrays.copyOfRange(message, 0, 333));
            peer.sendMasked(false, 0x0, Arrays.copyOfRange(message, 333, 667));
            peer.sendMasked(true, 0x0, Arrays.copyOfRange(message, 667, 1000));

            assertEquals("é".repeat(500), receiver.text.get(5, SECONDS));
        }
    }

    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void aFrameWhosePayloadStopsEndsTheSessionAfterReadTimeout(boolean tls) throws Exception {
        var receiver = new Receiver(0);
        int port = start(receiver, tls ? serverContext : null);

        try (var peer = RawWebSocket.open(tls ? clientContext : null, port, "/ws", Map.of(), 0)) {
            peer.sendRaw(headerAndMask(true, 0x2, 1000));
            peer.sendRaw(new byte[100]); // then nothing more

            assertEquals(CloseCodes.ABNORMAL_CLOSURE, receiver.closeCode.get(5, SECONDS));
            assertTrue(peer.awaitEof(Duration.ofSeconds(5)), "the connection must be closed");
            assertTimedOutInAMessage(receiver);
        }
    }

    /** A message left half received holds what it assembled: it has a deadline, and the session ends with 1008. */
    @Test
    void aMessageLeftHalfReceivedEndsTheSessionAfterReadTimeout() throws Exception {
        var receiver = new Receiver(0);
        int port = start(receiver);

        try (var peer = RawWebSocket.open(port, "/ws", Map.of(), 0)) {
            peer.sendMasked(false, 0x2, pattern(900 * 1024)); // then nothing more

            assertEquals(CloseCodes.POLICY_VIOLATION, receiver.closeCode.get(5, SECONDS));
            var close = peer.readFrame();
            assertEquals(0x8, close.opcode(), "a Close frame");
            assertEquals(CloseCodes.POLICY_VIOLATION, ((close.payload()[0] & 0xFF) << 8) | (close.payload()[1] & 0xFF));
            assertTrue(peer.awaitEof(Duration.ofSeconds(5)), "the connection must be closed");
        }
    }

    /**
     * A peer that answers with a Pong, again and again, just inside {@code readTimeout}, makes every read return in
     * time, and used to hold the fragment it sent for ever: the message has a deadline from its first fragment.
     */
    @Test
    void pongsDoNotKeepAMessageHalfReceivedForEver() throws Exception {
        var receiver = new Receiver(0);
        int port = start(receiver);

        try (var peer = RawWebSocket.open(port, "/ws", Map.of(), 0)) {
            peer.sendMasked(false, 0x1, "begin".getBytes(StandardCharsets.UTF_8));
            long start = System.nanoTime();
            var pongs = Thread.ofVirtual().start(() -> sendPongsUntilClosed(peer));
            try {
                assertEquals(CloseCodes.POLICY_VIOLATION, receiver.closeCode.get(10, SECONDS));
            } finally {
                pongs.interrupt();
            }
            assertTrue(
                    Duration.ofNanos(System.nanoTime() - start).compareTo(READ_TIMEOUT.dividedBy(2)) > 0,
                    "the message had its time");
            assertFalse(receiver.text.isDone(), "the message never completed");
        }
    }

    private static void sendPongsUntilClosed(RawWebSocket peer) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                peer.sendMasked(0xA, new byte[0]);
                java.util.concurrent.locks.LockSupport.parkNanos(
                        READ_TIMEOUT.dividedBy(5).toNanos());
            }
        } catch (IOException _) {
            // the server closed the connection: what the test waits for
        }
    }

    /** The session ended on a read timeout that names a WebSocket read, not a request body. */
    private static void assertTimedOutInAMessage(Receiver receiver) throws Exception {
        Throwable error = receiver.error.get(5, SECONDS);
        assertInstanceOf(SocketTimeoutException.class, error);
        assertTrue(error.getMessage().startsWith("WebSocket message read timed out"), error.getMessage());
    }

    @Test
    void aSessionIdleBetweenFramesOutlivesReadTimeout() throws Exception {
        var receiver = new Receiver(0);
        int port = start(receiver);

        try (var peer = RawWebSocket.open(port, "/ws", Map.of(), 0)) {
            peer.sendMasked(0x1, "first".getBytes(StandardCharsets.UTF_8));
            assertEquals("first", new String(peer.readFrame().payload(), StandardCharsets.UTF_8));

            var never = new CountDownLatch(1);
            assertFalse(never.await(READ_TIMEOUT.toMillis() * 2, MILLISECONDS), "an idle pause past readTimeout");

            peer.sendMasked(0x1, "second".getBytes(StandardCharsets.UTF_8));
            assertEquals("second", new String(peer.readFrame().payload(), StandardCharsets.UTF_8));
            assertFalse(receiver.closeCode.isDone(), "the idle session was not ended");
        }
    }

    /** The first bytes of a client frame up to its payload, which does not follow: the header and the mask. */
    private static byte[] headerAndMask(boolean fin, int opcode, long length) {
        byte[] header = RawWebSocket.maskedHeader(fin, opcode, length);
        byte[] both = Arrays.copyOf(header, header.length + MASK.length);
        System.arraycopy(MASK, 0, both, header.length, MASK.length);
        return both;
    }

    private static byte[] pattern(int size) {
        var bytes = new byte[size];
        for (int i = 0; i < size; i++) bytes[i] = (byte) (i * 31 + 5);
        return bytes;
    }

    private int start(WebSocketHandler handler) {
        return start(handler, null);
    }

    private int start(WebSocketHandler handler, SSLContext tls) {
        var router =
                Router.builder().add(WebSocketRoutes.webSocket("/ws", handler)).build();
        var builder = Server.builder().port(0).readTimeout(READ_TIMEOUT).handler(router);
        if (tls != null) builder.tls(tls);
        server = builder.build();
        server.start();
        return server.port();
    }

    /**
     * Sets the connection's limit in {@code onOpen} when {@code limit} is positive, records what arrives and
     * echoes text.
     */
    private static final class Receiver implements WebSocketHandler {

        private final int limit;
        private final CompletableFuture<byte[]> binary = new CompletableFuture<>();
        private final CompletableFuture<String> text = new CompletableFuture<>();
        private final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        private final CompletableFuture<Throwable> error = new CompletableFuture<>();
        private volatile int limitSeen;

        Receiver(int limit) {
            this.limit = limit;
        }

        @Override
        public void onOpen(WebSocket ws, Request handshake) {
            if (limit > 0) ws.maxMessageSize(limit);
            limitSeen = ws.maxMessageSize();
        }

        @Override
        public void onText(WebSocket ws, String message) throws IOException {
            text.complete(message);
            ws.sendText(message);
        }

        @Override
        public void onBinary(WebSocket ws, ByteBuffer data) {
            var bytes = new byte[data.remaining()];
            data.get(bytes);
            binary.complete(bytes);
        }

        @Override
        public void onError(WebSocket ws, Throwable failure) {
            error.complete(failure);
        }

        @Override
        public void onClose(WebSocket ws, int code, String reason) {
            closeCode.complete(code);
        }
    }
}
