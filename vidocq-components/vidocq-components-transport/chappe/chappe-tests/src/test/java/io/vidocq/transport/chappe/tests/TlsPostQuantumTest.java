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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Post-quantum hybrid key exchange (ML-KEM + elliptic curve, RFC 10024 / JEP 527) on a Chappe TLS server.
 * <p>
 * Chappe leaves the TLS named groups to the JDK. JDK 27 enables {@code X25519MLKEM768} by default, first of its list,
 * so a client that offers only that group must complete the handshake and get its response, over HTTP/1.1 and HTTP/2:
 * a TLS 1.3 handshake succeeds only on a group both sides share, so a client restricted to one group proves the server
 * negotiated it. Its key share is large (1 216 bytes from the client), so the ClientHello is also sent in small
 * pieces, to exercise the server's partial reads of the handshake.
 * <p>
 * Skipped on a JDK that does not have the group (25, the baseline).
 */
class TlsPostQuantumTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    private Server server;

    @BeforeAll
    static void contexts() throws Exception {
        var keys = TlsFixtures.selfSigned("chappe", "CN=localhost", "ip:127.0.0.1");
        serverContext = TlsFixtures.context(keys, null);
        clientContext = TlsFixtures.context(null, TlsFixtures.trustStore(TlsFixtures.certificate(keys, "chappe")));
    }

    @BeforeEach
    void start() {
        server = Server.builder()
                .port(0)
                .tls(serverContext)
                .handler(_ -> Response.ok("post-quantum"))
                .build();
        server.start();
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop();
    }

    @Test
    void http11OverTheDefaultHybridGroup() throws Exception {
        String group = assumeDefaultHybridGroup();
        assertTimeoutPreemptively(TIMEOUT, () -> {
            try (var socket = clientSocket(group, "http/1.1")) {
                socket.startHandshake();
                assertEquals("TLSv1.3", socket.getSession().getProtocol());
                assertEquals("http/1.1", socket.getApplicationProtocol());
                String response = exchange(socket.getInputStream(), socket.getOutputStream());
                assertTrue(response.startsWith("HTTP/1.1 200"), response);
                assertTrue(response.endsWith("post-quantum"), response);
            }
        });
    }

    @Test
    void http2OverTheDefaultHybridGroup() throws Exception {
        String group = assumeDefaultHybridGroup();
        assertTimeoutPreemptively(TIMEOUT, () -> {
            try (var socket = clientSocket(group, "h2")) {
                socket.startHandshake();
                assertEquals("h2", socket.getApplicationProtocol());
                OutputStream out = socket.getOutputStream();
                out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.write(new byte[] {0, 0, 0, 4, 0, 0, 0, 0, 0}); // empty SETTINGS
                out.flush();
                byte[] header = socket.getInputStream().readNBytes(9);
                assertEquals(9, header.length, "no frame from the server");
                assertEquals(4, header[3], "the server's first frame is not SETTINGS");
            }
        });
    }

    @Test
    void hybridClientHelloInSmallPieces() throws Exception {
        String group = assumeDefaultHybridGroup();
        assertTimeoutPreemptively(TIMEOUT, () -> {
            try (var socket = new Socket()) {
                socket.setTcpNoDelay(true);
                socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()));
                var engine = clientContext.createSSLEngine("127.0.0.1", server.port());
                engine.setUseClientMode(true);
                engine.setSSLParameters(parameters(group, "http/1.1"));
                String response = new PiecewiseClient(engine, socket, 97).get();
                assertTrue(response.startsWith("HTTP/1.1 200"), response);
            }
        });
    }

    private SSLSocket clientSocket(String group, String protocol) throws IOException {
        var socket = (SSLSocket) clientContext.getSocketFactory().createSocket("127.0.0.1", server.port());
        socket.setSSLParameters(parameters(group, protocol));
        return socket;
    }

    private static SSLParameters parameters(String group, String protocol) {
        var parameters = new SSLParameters();
        parameters.setProtocols(new String[] {"TLSv1.3"});
        parameters.setNamedGroups(new String[] {group});
        parameters.setApplicationProtocols(new String[] {protocol});
        parameters.setServerNames(java.util.List.of());
        return parameters;
    }

    /** {@code X25519MLKEM768}; skips the test when this JDK does not enable it by default (before JDK 27). */
    private static String assumeDefaultHybridGroup() throws Exception {
        String group = "X25519MLKEM768";
        String[] enabled = SSLContext.getDefault().getDefaultSSLParameters().getNamedGroups();
        assumeTrue(
                enabled != null && Arrays.asList(enabled).contains(group),
                () -> group + " is not a default named group of JDK " + Runtime.version());
        return group;
    }

    private static String exchange(InputStream in, OutputStream out) throws IOException {
        out.write(request());
        out.flush();
        return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
    }

    private static byte[] request() {
        return "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * A TLS client on an {@link SSLEngine} that writes every handshake flight to the socket in pieces of
     * {@code piece} bytes, flushed one by one, then sends one HTTP/1.1 request and reads the response to the end.
     */
    private record PiecewiseClient(SSLEngine engine, Socket socket, int piece) {

        String get() throws IOException {
            var session = engine.getSession();
            var netOut = ByteBuffer.allocate(session.getPacketBufferSize());
            var netIn = ByteBuffer.allocate(session.getPacketBufferSize() * 4);
            var appIn = ByteBuffer.allocate(session.getApplicationBufferSize() * 4);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            engine.beginHandshake();
            HandshakeStatus status = engine.getHandshakeStatus();
            while (status != HandshakeStatus.FINISHED && status != HandshakeStatus.NOT_HANDSHAKING) {
                switch (status) {
                    case NEED_WRAP -> {
                        netOut.clear();
                        status = engine.wrap(ByteBuffer.allocate(0), netOut).getHandshakeStatus();
                        netOut.flip();
                        writeInPieces(out, netOut);
                    }
                    case NEED_UNWRAP, NEED_UNWRAP_AGAIN -> {
                        netIn.flip();
                        var result = engine.unwrap(netIn, appIn);
                        netIn.compact();
                        status = result.getHandshakeStatus();
                        if (result.getStatus() == javax.net.ssl.SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                            readSome(in, netIn);
                        }
                    }
                    case NEED_TASK -> {
                        Runnable task;
                        while ((task = engine.getDelegatedTask()) != null) task.run();
                        status = engine.getHandshakeStatus();
                    }
                    default -> throw new IllegalStateException(status.toString());
                }
            }
            netOut.clear();
            engine.wrap(ByteBuffer.wrap(request()), netOut);
            netOut.flip();
            writeInPieces(out, netOut);
            var response = new ByteArrayOutputStream();
            while (true) {
                netIn.flip();
                var result = engine.unwrap(netIn, appIn);
                netIn.compact();
                appIn.flip();
                response.write(appIn.array(), appIn.position(), appIn.remaining());
                appIn.clear();
                if (result.getStatus() == javax.net.ssl.SSLEngineResult.Status.CLOSED) break;
                boolean needsBytes = result.getStatus() == javax.net.ssl.SSLEngineResult.Status.BUFFER_UNDERFLOW
                        || result.bytesConsumed() == 0;
                if (needsBytes && !readSome(in, netIn)) break;
            }
            return response.toString(StandardCharsets.US_ASCII);
        }

        private void writeInPieces(OutputStream out, ByteBuffer bytes) throws IOException {
            while (bytes.hasRemaining()) {
                int n = Math.min(piece, bytes.remaining());
                out.write(bytes.array(), bytes.arrayOffset() + bytes.position(), n);
                out.flush();
                bytes.position(bytes.position() + n);
                // Spaces the pieces out, so that the server reads them one by one; nothing is awaited.
                LockSupport.parkNanos(1_000_000);
            }
        }

        /** Reads what the socket has into {@code buffer}; false at the end of the stream. */
        private static boolean readSome(InputStream in, ByteBuffer buffer) throws IOException {
            int n = in.read(buffer.array(), buffer.arrayOffset() + buffer.position(), buffer.remaining());
            if (n < 0) return false;
            buffer.position(buffer.position() + n);
            return true;
        }
    }
}
