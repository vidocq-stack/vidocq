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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * BUG-20261203-24: the HTTP/1.1 waits of a connection are all bounded.
 *
 * <ul>
 *   <li>Once the first byte of a request head arrived, the rest of the head was read with no
 *       deadline: a client sending {@code G} and then nothing held the connection and its thread for
 *       as long as it liked. The head is now bounded as a whole by {@code readTimeout}, from its first
 *       byte: a client that sends one byte just under the timeout, again and again, is cut too.</li>
 *   <li>Over TLS, neither the first read after the handshake nor the wait between two keep-alive
 *       requests was bounded by {@code idleTimeout}.</li>
 * </ul>
 *
 * <p>Each assertion waits for the server's close with a client {@code SO_TIMEOUT} well above the
 * bound under test, so a close seen before it is the server's, not the client's.
 */
class Http1RequestWaitBoundsTest {

    /** Far above every bound under test: the idle bound must not be what closes a head under test. */
    private static final Duration LONG = Duration.ofSeconds(30);

    private static final int CLIENT_TIMEOUT_MS = 5_000;

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    private Server server;

    @BeforeAll
    static void contexts() throws Exception {
        KeyStore serverKeys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        KeyStore trustServer = TlsFixtures.trustStore(TlsFixtures.certificate(serverKeys, "server"));
        serverContext = TlsFixtures.context(serverKeys, trustServer);
        clientContext = TlsFixtures.context(null, trustServer);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop();
    }

    private int start(Duration readTimeout, Duration idleTimeout, boolean tls) {
        var builder = Server.builder()
                .host("127.0.0.1")
                .port(0)
                .readTimeout(readTimeout)
                .idleTimeout(idleTimeout)
                .writeTimeout(Duration.ofSeconds(5))
                .handler(req -> Response.ok("pong"));
        if (tls) builder.tls(serverContext, ClientAuth.NONE);
        server = builder.build();
        server.start();
        return server.port();
    }

    // --- The request head, cleartext ---------------------------------------------------------

    /** The repro of the review: one byte, then silence. The head deadline closes the connection. */
    @Test
    void aHeadStalledAfterItsFirstByteIsClosedAtTheReadTimeout() throws IOException {
        int port = start(Duration.ofMillis(300), LONG, false);
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(CLIENT_TIMEOUT_MS);
            send(socket.getOutputStream(), "G");
            long start = System.nanoTime();
            assertClosedWithoutResponse(socket.getInputStream(), start, 250);
        }
    }

    /**
     * One byte every 100 ms: a per-read bound of 500 ms would never fire, since every read completes.
     * The bound covers the whole head, so the client is cut long before its head is complete.
     */
    @Test
    void aDripFedHeadIsCutAtItsDeadline() throws IOException, InterruptedException {
        int port = start(Duration.ofMillis(500), LONG, false);
        byte[] head =
                "GET / HTTP/1.1\r\nHost: localhost\r\nX-Padding: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII);
        var sent = new AtomicInteger();
        var done = new AtomicBoolean();
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(CLIENT_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            long start = System.nanoTime();
            Thread feeder = Thread.ofVirtual().name("head-drip-feeder").start(() -> dripFeed(out, head, sent, done));
            try {
                assertClosedWithoutResponse(socket.getInputStream(), start, 400);
                int sentAtClose = sent.get();
                assertTrue(
                        sentAtClose < head.length,
                        "cut before the whole head was sent (" + sentAtClose + "/" + head.length + ")");
            } finally {
                done.set(true);
                feeder.interrupt();
                assertTrue(feeder.join(Duration.ofSeconds(5)), "the drip feeder must stop");
            }
        }
    }

    /** A head that arrives in parts, all within the bound, is served. */
    @Test
    void aHeadSentInPartsWithinTheReadTimeoutIsServed() throws IOException {
        int port = start(Duration.ofSeconds(2), LONG, false);
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(CLIENT_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            send(out, "GET / HT");
            letTimePass(Duration.ofMillis(200));
            send(out, "TP/1.1\r\nHost: local");
            letTimePass(Duration.ofMillis(200));
            send(out, "host\r\n\r\n");
            assertTrue(readOneResponse(socket.getInputStream()).startsWith("HTTP/1.1 200"));
        }
    }

    /**
     * The head bound starts at the first byte of each head: neither the keep-alive gap before it,
     * longer than {@code readTimeout} but shorter than {@code idleTimeout}, nor the previous request,
     * counts against it.
     */
    @Test
    void theHeadBoundStartsAtTheFirstByteOfEachRequest() throws IOException {
        int port = start(Duration.ofMillis(400), LONG, false);
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(CLIENT_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            assertTrue(get(out, in).startsWith("HTTP/1.1 200"), "first request");
            letTimePass(Duration.ofMillis(700));
            assertTrue(get(out, in).startsWith("HTTP/1.1 200"), "a request after a keep-alive gap past readTimeout");
        }
    }

    // --- TLS -----------------------------------------------------------------------------------

    /** A client that completes its handshake and then sends nothing is closed at the idle timeout. */
    @Test
    void aTlsClientSilentAfterItsHandshakeIsClosedAtTheIdleTimeout() throws IOException {
        int port = start(LONG, Duration.ofMillis(800), true);
        try (var socket = tlsSocket(port)) {
            socket.startHandshake();
            long start = System.nanoTime();
            assertClosedWithoutResponse(socket.getInputStream(), start, 600);
        }
    }

    /** After a response, an idle TLS keep-alive connection is closed at the idle timeout. */
    @Test
    void anIdleTlsKeepAliveConnectionIsClosedAtTheIdleTimeout() throws IOException {
        int port = start(LONG, Duration.ofMillis(800), true);
        try (var socket = tlsSocket(port)) {
            socket.startHandshake();
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            assertTrue(get(out, in).startsWith("HTTP/1.1 200"), "first request");
            long start = System.nanoTime();
            assertClosedWithoutResponse(in, start, 600);
        }
    }

    /** TLS keep-alive requests whose gaps stay under the idle timeout keep the connection. */
    @Test
    void anActiveTlsKeepAliveConnectionSurvives() throws IOException {
        int port = start(LONG, Duration.ofSeconds(2), true);
        try (var socket = tlsSocket(port)) {
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            for (int i = 0; i < 3; i++) {
                letTimePass(Duration.ofMillis(300));
                assertTrue(get(out, in).startsWith("HTTP/1.1 200"), "request " + i);
            }
        }
    }

    /** Over TLS too, a head stalled after its first byte is closed at the read timeout. */
    @Test
    void aTlsHeadStalledAfterItsFirstByteIsClosedAtTheReadTimeout() throws IOException {
        int port = start(Duration.ofMillis(300), LONG, true);
        try (var socket = tlsSocket(port)) {
            socket.startHandshake();
            send(socket.getOutputStream(), "G");
            long start = System.nanoTime();
            assertClosedWithoutResponse(socket.getInputStream(), start, 250);
        }
    }

    // -------------------------------------------------------------------------------------------

    private static SSLSocket tlsSocket(int port) throws IOException {
        var socket = (SSLSocket) clientContext.getSocketFactory().createSocket("127.0.0.1", port);
        socket.setSoTimeout(CLIENT_TIMEOUT_MS);
        return socket;
    }

    /**
     * Waits for the server's close, which must come without a response, at least {@code minMs} after
     * {@code start}, and before the client's {@code SO_TIMEOUT}.
     */
    private static void assertClosedWithoutResponse(InputStream in, long start, long minMs) throws IOException {
        var received = new StringBuilder();
        boolean closed = awaitServerClose(in, received);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(closed, "the server must close the connection");
        assertEquals("", received.toString(), "no response before the close");
        assertTrue(elapsedMs >= minMs, "closed by the bound, not earlier (" + elapsedMs + " ms)");
        assertTrue(elapsedMs < CLIENT_TIMEOUT_MS - 500, "closed by the server (" + elapsedMs + " ms)");
    }

    /**
     * Reads until the server's close: EOF, or a reset or TLS failure (a byte the client sent after the
     * server's close may make the stack answer with one). A client {@code SO_TIMEOUT} is a failure.
     */
    private static boolean awaitServerClose(InputStream in, StringBuilder received) throws IOException {
        try {
            int b;
            while ((b = in.read()) != -1) received.append((char) b);
            return true;
        } catch (SocketTimeoutException e) {
            throw e;
        } catch (IOException _) {
            return true;
        }
    }

    /** Writes {@code head} one byte every 100 ms, until it is all sent, the write fails or the test ends. */
    private static void dripFeed(OutputStream out, byte[] head, AtomicInteger sent, AtomicBoolean done) {
        try {
            for (byte b : head) {
                if (done.get()) return;
                out.write(b);
                out.flush();
                sent.incrementAndGet();
                letTimePass(Duration.ofMillis(100));
            }
        } catch (IOException _) {
            // the server closed the connection
        }
    }

    /** Lets {@code duration} pass: the pause is the stimulus under test, there is nothing to wait on. */
    private static void letTimePass(Duration duration) {
        long deadline = System.nanoTime() + duration.toNanos();
        for (long left = duration.toNanos(); left > 0; left = deadline - System.nanoTime()) {
            if (Thread.currentThread().isInterrupted()) return;
            LockSupport.parkNanos(left);
        }
    }

    private static void send(OutputStream out, String data) throws IOException {
        out.write(data.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String get(OutputStream out, InputStream in) throws IOException {
        send(out, "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n");
        return readOneResponse(in);
    }

    private static String readOneResponse(InputStream in) throws IOException {
        var sb = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            sb.append((char) b);
            int headerEnd = sb.indexOf("\r\n\r\n");
            if (headerEnd >= 0 && sb.length() - (headerEnd + 4) >= contentLength(sb.substring(0, headerEnd + 4))) {
                return sb.toString();
            }
        }
        return sb.toString();
    }

    private static int contentLength(String headers) {
        var clIdx = headers.toLowerCase(Locale.ROOT).indexOf("content-length: ");
        if (clIdx < 0) return 0;
        var clEnd = headers.indexOf("\r\n", clIdx);
        return Integer.parseInt(headers.substring(clIdx + 16, clEnd).trim());
    }
}
