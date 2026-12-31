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

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;

import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.http.SslHandler;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A TLS record whose header declares more bytes than {@code SslHandler}'s network buffer holds
 * (BUG-20261203-17). The JDK's {@code SSLEngine} accepts records up to 33,093 bytes for
 * compatibility ("large fragments"): for one longer than the buffer it enlarges the session's
 * packet size and answers {@code BUFFER_UNDERFLOW}. A buffer that was never grown stayed full, the
 * socket read returned 0 at once, and the loop went round again: a virtual thread that never
 * parked, before any certificate was checked. Each test bounds what it waits for, and closes the
 * socket at the end, which ends a spinning loop.
 * <p>
 * After the handshake, the JDK 25 engine refuses such a record itself ("Input record too big"): the
 * negotiated session has a fixed maximum packet size. The application data cases guard that the read
 * ends or parks whatever the engine does.
 */
class TlsOversizedRecordTest {

    /** The record length every case declares: more than the default buffer, less than the engine's maximum. */
    private static final int DECLARED_LENGTH = 20_000;

    /** What a loop that does not spin has to end in: far above a failed decryption, far below a hang. */
    private static final Duration PROMPTLY = Duration.ofSeconds(5);

    /** Time for the server to read what the client sent and to reach its next read. */
    private static final Duration SETTLE = Duration.ofMillis(300);

    /** The interval between two samples of a thread's state. */
    private static final Duration SAMPLE_INTERVAL = Duration.ofMillis(30);

    private static SSLContext serverContext;
    private static SSLContext clientContext; // trusts the server, presents no certificate

    /** The network buffer of a fresh {@code SslHandler}: the packet size of an engine before its handshake. */
    private static int bufferCapacity;

    @BeforeAll
    static void contexts() throws Exception {
        KeyStore serverKeys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        KeyStore trustServer = TlsFixtures.trustStore(TlsFixtures.certificate(serverKeys, "server"));
        serverContext = TlsFixtures.context(serverKeys, trustServer);
        clientContext = TlsFixtures.context(null, trustServer);
        bufferCapacity = serverContext.createSSLEngine().getSession().getPacketBufferSize();
        assertTrue(DECLARED_LENGTH + 5 > bufferCapacity, "the declared record must not fit the buffer");
    }

    // -------------------------------------------------------------------------
    // Handshake
    // -------------------------------------------------------------------------

    /** The whole oversized record arrives: the engine reads it and rejects it, the handshake ends. */
    @Test
    void aWholeOversizedHandshakeRecordEndsTheHandshake() throws Exception {
        try (var pair = Pair.open()) {
            Running handshake = pair.serverHandshake();
            pair.rawClientOut().write(tlsRecord(0x16, 0x0301, DECLARED_LENGTH, DECLARED_LENGTH));
            pair.rawClientOut().flush();
            assertEndsInFailure(handshake, "the handshake");
        }
    }

    /** Only part of the oversized record arrives: the handshake waits for the rest without spinning. */
    @Test
    void aPartialOversizedHandshakeRecordParksTheHandshake() throws Exception {
        try (var pair = Pair.open()) {
            Running handshake = pair.serverHandshake();
            pair.rawClientOut().write(tlsRecord(0x16, 0x0301, DECLARED_LENGTH, bufferCapacity));
            pair.rawClientOut().flush();
            assertParks(handshake, "the handshake");
        }
    }

    // -------------------------------------------------------------------------
    // Application data, after the handshake
    // -------------------------------------------------------------------------

    /**
     * Declared lengths after the handshake: 16,720 would pass the engine's application buffer check
     * against a buffer that was never grown, 20,000 would not.
     */
    static List<Arguments> applicationRecords() {
        List<Arguments> cases = new ArrayList<>();
        for (String protocol : List.of("TLSv1.2", "TLSv1.3")) {
            for (int declared : List.of(16_720, DECLARED_LENGTH)) {
                cases.add(Arguments.of(protocol, declared));
            }
        }
        return cases;
    }

    /** The whole oversized record arrives: the engine fails to decrypt it, the read ends. */
    @ParameterizedTest(name = "{0}, {1} bytes")
    @MethodSource("applicationRecords")
    void aWholeOversizedApplicationRecordEndsTheRead(String protocol, int declared) throws Exception {
        try (var pair = Pair.open()) {
            pair.handshake(protocol);
            Running read = pair.serverRead();
            pair.rawClientOut().write(tlsRecord(0x17, 0x0303, declared, declared));
            pair.rawClientOut().flush();
            assertEndsInFailure(read, "the read");
        }
    }

    /** Only part of the oversized record arrives: the read refuses it or waits for the rest, without spinning. */
    @ParameterizedTest(name = "{0}, {1} bytes")
    @MethodSource("applicationRecords")
    void aPartialOversizedApplicationRecordDoesNotSpinTheRead(String protocol, int declared) throws Exception {
        try (var pair = Pair.open()) {
            pair.handshake(protocol);
            Running read = pair.serverRead();
            pair.rawClientOut().write(tlsRecord(0x17, 0x0303, declared, bufferCapacity));
            pair.rawClientOut().flush();
            assertEndsOrParks(read, "the read");
        }
    }

    // -------------------------------------------------------------------------
    // A legitimate large fragment
    // -------------------------------------------------------------------------

    /**
     * A peer that sends its ClientHello in one record longer than the default buffer, which the
     * JDK accepts: the server grows its buffers and serves the request. The client offers enough
     * ALPN protocols to make a ClientHello of about 20 KB; the JDK splits it into two records, and
     * a proxy joins them into one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"TLSv1.2", "TLSv1.3"})
    void aClientHelloInOneLargeRecordIsServed(String protocol) throws Exception {
        Server server = Server.builder()
                .port(0)
                .tls(serverContext, ClientAuth.NONE)
                .handler(_ -> Response.ok("ok"))
                .build();
        server.start();
        try (var proxy = JoiningProxy.to(server.port());
                var socket = (SSLSocket) clientContext.getSocketFactory().createSocket("127.0.0.1", proxy.port())) {
            socket.setSoTimeout((int) PROMPTLY.toMillis());
            var params = socket.getSSLParameters();
            params.setProtocols(new String[] {protocol});
            params.setApplicationProtocols(manyAlpnProtocolsAndHttp11());
            socket.setSSLParameters(params);

            String response;
            try {
                var out = socket.getOutputStream();
                out.write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(US_ASCII));
                out.flush();
                response = new String(socket.getInputStream().readAllBytes(), US_ASCII);
            } catch (IOException e) {
                throw new AssertionError(
                        "the exchange failed; the client's first record: " + proxy.firstRecord() + ", joined: "
                                + proxy.joinedLength(),
                        e);
            }

            assertTrue(
                    proxy.joinedLength() > bufferCapacity,
                    "the proxy must have sent the ClientHello in one record longer than the buffer; the client's "
                            + "first record: " + proxy.firstRecord() + ", joined: " + proxy.joinedLength());
            assertTrue(response.startsWith("HTTP/1.1 200"), response);
            assertTrue(response.endsWith("ok"), response);
        } finally {
            server.stop();
        }
    }

    /** About 20 KB of ALPN protocol names, then {@code http/1.1}, the one the server picks. */
    private static String[] manyAlpnProtocolsAndHttp11() {
        List<String> protocols = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            protocols.add("p" + i + "-" + "x".repeat(240));
        }
        protocols.add("http/1.1");
        return protocols.toArray(String[]::new);
    }

    // -------------------------------------------------------------------------
    // Assertions
    // -------------------------------------------------------------------------

    private static void assertEndsInFailure(Running running, String what) throws InterruptedException {
        try {
            Object result = running.result().get(PROMPTLY.toMillis(), TimeUnit.MILLISECONDS);
            // A read may also end on -1; the handshake has no value
            assertEquals(-1, result, what + " must not deliver data from a record it could not read");
        } catch (TimeoutException _) {
            fail(what + " must end once the engine has the whole record; its thread is "
                    + running.thread().getState());
        } catch (ExecutionException e) {
            assertInstanceOf(IOException.class, e.getCause(), what + " must fail with an IOException");
        }
    }

    /**
     * Samples the thread's state while it waits for the rest of a record: a loop that waits for
     * bytes parks in the socket read (WAITING), one that spins stays RUNNABLE.
     */
    private static void assertParks(Running running, String what) {
        letTimePass(SETTLE);
        assertFalse(
                running.result().isDone(), what + " must still wait for the rest of the record: " + outcome(running));
        assertParked(running, what);
    }

    /**
     * After part of a record the engine may refuse at once ("Input record too big"), or wait for the
     * rest of it: either way the thread ends or parks, it does not spin.
     */
    private static void assertEndsOrParks(Running running, String what) throws InterruptedException {
        letTimePass(SETTLE);
        if (running.result().isDone()) {
            assertEndsInFailure(running, what);
        } else {
            assertParked(running, what);
        }
    }

    private static void assertParked(Running running, String what) {
        int parked = 0;
        List<Thread.State> states = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Thread.State state = running.thread().getState();
            states.add(state);
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) parked++;
            letTimePass(SAMPLE_INTERVAL);
        }
        assertTrue(parked >= 7, what + " must park while it waits for the rest of the record, not spin: " + states);
    }

    /**
     * Lets {@code duration} pass. The spin these tests look for has no observable end to wait on: a
     * thread that spins and one that parks differ only in the states sampled over time, so the
     * samples need time between them, and the server time to reach its next read first.
     */
    private static void letTimePass(Duration duration) {
        long deadline = System.nanoTime() + duration.toNanos();
        for (long left = duration.toNanos(); left > 0; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }

    /** The result of a step that ended, with the message of its failure. */
    private static String outcome(Running running) {
        try {
            return "returned " + running.result().getNow(null);
        } catch (java.util.concurrent.CompletionException e) {
            return "failed with " + e.getCause();
        }
    }

    /**
     * A TLS record header of {@code type} and {@code version} declaring {@code declared} bytes,
     * followed by {@code sent} zero bytes of it.
     */
    private static byte[] tlsRecord(int type, int version, int declared, int sent) {
        byte[] bytes = new byte[5 + sent];
        bytes[0] = (byte) type;
        bytes[1] = (byte) (version >> 8);
        bytes[2] = (byte) version;
        bytes[3] = (byte) (declared >> 8);
        bytes[4] = (byte) declared;
        return bytes;
    }

    // -------------------------------------------------------------------------
    // Fixtures
    // -------------------------------------------------------------------------

    /** A step of the server side running on its own virtual thread. */
    private record Running(Thread thread, CompletableFuture<Object> result) {}

    @FunctionalInterface
    private interface Step {
        Object run() throws Exception;
    }

    private static Running run(String name, Step step) {
        var result = new CompletableFuture<Object>();
        Thread thread = Thread.ofVirtual().name(name).start(() -> {
            try {
                result.complete(step.run());
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        });
        return new Running(thread, result);
    }

    /**
     * A loopback connection: the server side is an {@link SslHandler} on the accepted channel; the
     * client side is a plain socket, over which a TLS socket can be layered, and whose raw output
     * stream puts any byte on the wire.
     */
    private static final class Pair implements AutoCloseable {

        private final ServerSocketChannel listener;
        private final Socket rawClient;
        private final SocketChannel serverChannel;
        private final SslHandler ssl;

        private Pair(ServerSocketChannel listener, Socket rawClient, SocketChannel serverChannel) {
            this.listener = listener;
            this.rawClient = rawClient;
            this.serverChannel = serverChannel;
            SSLEngine engine = serverContext.createSSLEngine();
            engine.setUseClientMode(false);
            this.ssl = new SslHandler(serverChannel, engine, Duration.ofSeconds(2));
        }

        static Pair open() throws IOException {
            var listener = ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            var rawClient = new Socket();
            rawClient.connect(listener.getLocalAddress());
            rawClient.setSoTimeout((int) PROMPTLY.toMillis());
            return new Pair(listener, rawClient, listener.accept());
        }

        OutputStream rawClientOut() throws IOException {
            return rawClient.getOutputStream();
        }

        /** The server's handshake, with no deadline: only the socket's close ends a loop that spins. */
        Running serverHandshake() {
            return run("server-handshake", () -> {
                ssl.doHandshake();
                return null;
            });
        }

        Running serverRead() {
            return run("server-read", () -> ssl.read(ByteBuffer.allocate(64 * 1024)));
        }

        /** A complete handshake of {@code protocol}, with a TLS socket layered over the raw client. */
        void handshake(String protocol) throws Exception {
            Running handshake = serverHandshake();
            var client = (SSLSocket)
                    clientContext.getSocketFactory().createSocket(rawClient, "127.0.0.1", rawClient.getPort(), false);
            var params = client.getSSLParameters();
            params.setProtocols(new String[] {protocol});
            client.setSSLParameters(params);
            client.startHandshake();
            handshake.result().get(PROMPTLY.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public void close() throws IOException {
            try (listener;
                    rawClient;
                    serverChannel) {
                // closing the server channel ends a server loop still running
            }
        }
    }

    /**
     * A loopback proxy that joins the client's first two records into one when the first is a
     * handshake record whose message does not end in it (the JDK split it), then relays every byte
     * as is.
     */
    private static final class JoiningProxy implements AutoCloseable {

        private final ServerSocket listener;
        private final int upstreamPort;
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private volatile int joinedLength;
        private volatile String firstRecord = "none";

        private JoiningProxy(ServerSocket listener, int upstreamPort) {
            this.listener = listener;
            this.upstreamPort = upstreamPort;
        }

        static JoiningProxy to(int upstreamPort) throws IOException {
            var proxy = new JoiningProxy(new ServerSocket(0, 1, InetAddress.getLoopbackAddress()), upstreamPort);
            Thread.ofVirtual().name("joining-proxy").start(proxy::serve);
            return proxy;
        }

        int port() {
            return listener.getLocalPort();
        }

        /** The length of the joined record sent upstream, or 0 when nothing was joined. */
        int joinedLength() {
            return joinedLength;
        }

        /** The type and length of the first record the client sent, for a failure message. */
        String firstRecord() {
            return firstRecord;
        }

        private void serve() {
            try {
                Socket client = listener.accept();
                Socket upstream = new Socket(InetAddress.getLoopbackAddress(), upstreamPort);
                sockets.add(client);
                sockets.add(upstream);
                InputStream fromUpstream = upstream.getInputStream();
                OutputStream toClient = client.getOutputStream();
                Thread.ofVirtual().start(() -> pipe(fromUpstream, toClient));
                var in = new DataInputStream(client.getInputStream());
                var out = upstream.getOutputStream();
                byte[] first = readRecord(in);
                int firstLength = first.length - 5;
                firstRecord = "type " + first[0] + ", length " + firstLength;
                if (first[0] == 0x16 && firstLength >= 4 && handshakeMessageLength(first) + 4 > firstLength) {
                    byte[] second = readRecord(in);
                    if (second[0] == 0x16) {
                        int joined = firstLength + second.length - 5;
                        byte[] header = {first[0], first[1], first[2], (byte) (joined >> 8), (byte) joined};
                        out.write(header);
                        out.write(first, 5, firstLength);
                        out.write(second, 5, second.length - 5);
                        joinedLength = joined + 5;
                    } else {
                        out.write(first);
                        out.write(second);
                    }
                } else {
                    out.write(first);
                }
                out.flush();
                pipe(in, out);
            } catch (IOException _) {
                // the test closes the proxy
            }
        }

        /** The length the first handshake message of a handshake record declares. */
        private static int handshakeMessageLength(byte[] tlsRecord) {
            return ((tlsRecord[6] & 0xFF) << 16) | ((tlsRecord[7] & 0xFF) << 8) | (tlsRecord[8] & 0xFF);
        }

        private static byte[] readRecord(DataInputStream in) throws IOException {
            byte[] header = new byte[5];
            in.readFully(header);
            int length = ((header[3] & 0xFF) << 8) | (header[4] & 0xFF);
            byte[] tlsRecord = new byte[5 + length];
            System.arraycopy(header, 0, tlsRecord, 0, 5);
            in.readFully(tlsRecord, 5, length);
            return tlsRecord;
        }

        private static void pipe(InputStream in, OutputStream out) {
            try {
                in.transferTo(out);
            } catch (IOException _) {
                // one side closed
            }
        }

        @Override
        public void close() throws IOException {
            listener.close();
            for (Socket socket : sockets) socket.close();
        }
    }
}
