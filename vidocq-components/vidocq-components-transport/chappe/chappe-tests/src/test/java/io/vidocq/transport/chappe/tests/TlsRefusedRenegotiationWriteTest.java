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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

import io.vidocq.transport.chappe.http.SslHandler;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A write after a refused TLS 1.2 renegotiation (BUG-20261203-17). The reader refuses the client's
 * new handshake without running the engine's delegated tasks; the engine then answers every wrap
 * with {@code OK}, nothing consumed, nothing produced, {@code NEED_TASK}. The write loop went round
 * forever holding {@code writeLock}, so {@code close()} could not stop it either: on HTTP/1.1 the
 * error response to the failed body read, on HTTP/2 or WebSocket any concurrent writer. Each test
 * bounds what it waits for.
 */
class TlsRefusedRenegotiationWriteTest {

    private static final Duration PROMPTLY = Duration.ofSeconds(5);

    private static SSLContext serverContext;
    private static SSLContext clientContext;

    @BeforeAll
    static void contexts() throws Exception {
        KeyStore serverKeys = TlsFixtures.selfSigned("server", "CN=localhost", "ip:127.0.0.1");
        KeyStore trustServer = TlsFixtures.trustStore(TlsFixtures.certificate(serverKeys, "server"));
        serverContext = TlsFixtures.context(serverKeys, trustServer);
        clientContext = TlsFixtures.context(null, trustServer);
    }

    /** HTTP/1.1: the thread whose read refused the renegotiation then writes its error response. */
    @Test
    void theWriteAfterARefusedRenegotiationEnds() throws Exception {
        try (var connection = Connection.open()) {
            var read = CompletableFuture.supplyAsync(connection::read, Thread::startVirtualThread);
            connection.renegotiate();
            var refusal =
                    assertThrows(ExecutionException.class, () -> read.get(PROMPTLY.toMillis(), TimeUnit.MILLISECONDS));
            assertInstanceOf(
                    SSLException.class, refusal.getCause().getCause(), "the read must refuse the renegotiation");

            var write = CompletableFuture.runAsync(connection::writeResponse, Thread::startVirtualThread);
            assertEndsInFailure(write, "the write after the refusal");
        }
    }

    /** HTTP/2 or WebSocket: a writer on its own thread while the reader refuses the renegotiation. */
    @Test
    void aConcurrentWriterEndsWhenTheReaderRefusesARenegotiation() throws Exception {
        try (var connection = Connection.open()) {
            var writing = new AtomicBoolean();
            var writer = CompletableFuture.runAsync(
                    () -> {
                        writing.set(true);
                        while (true) connection.writeResponse();
                    },
                    Thread::startVirtualThread);
            var read = CompletableFuture.supplyAsync(connection::read, Thread::startVirtualThread);
            while (!writing.get()) Thread.onSpinWait();
            connection.renegotiate();
            var refusal =
                    assertThrows(ExecutionException.class, () -> read.get(PROMPTLY.toMillis(), TimeUnit.MILLISECONDS));
            assertInstanceOf(
                    SSLException.class, refusal.getCause().getCause(), "the read must refuse the renegotiation");

            assertEndsInFailure(writer, "the concurrent writer");
        }
    }

    private static void assertEndsInFailure(CompletableFuture<?> step, String what) throws InterruptedException {
        try {
            step.get(PROMPTLY.toMillis(), TimeUnit.MILLISECONDS);
            fail(what + " must fail: the connection can no longer be written");
        } catch (TimeoutException _) {
            fail(what + " must end once the renegotiation is refused, not spin");
        } catch (ExecutionException e) {
            assertInstanceOf(IOException.class, e.getCause().getCause(), what + " must fail with an IOException");
        }
    }

    /**
     * A TLS 1.2 loopback connection: the server side is an {@link SslHandler}; the client is a TLS
     * socket that drains whatever the server sends.
     */
    private static final class Connection implements AutoCloseable {

        private final ServerSocketChannel listener;
        private final Socket rawClient;
        private final SSLSocket client;
        private final SocketChannel serverChannel;
        private final SslHandler ssl;

        private Connection(ServerSocketChannel listener, Socket rawClient, SocketChannel serverChannel)
                throws Exception {
            this.listener = listener;
            this.rawClient = rawClient;
            this.serverChannel = serverChannel;
            SSLEngine engine = serverContext.createSSLEngine();
            engine.setUseClientMode(false);
            this.ssl = new SslHandler(serverChannel, engine, Duration.ofSeconds(2));

            var handshake = CompletableFuture.runAsync(
                    () -> {
                        try {
                            ssl.doHandshake();
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    },
                    Thread::startVirtualThread);
            this.client = (SSLSocket)
                    clientContext.getSocketFactory().createSocket(rawClient, "127.0.0.1", rawClient.getPort(), true);
            var params = client.getSSLParameters();
            params.setProtocols(new String[] {"TLSv1.2"});
            client.setSSLParameters(params);
            client.startHandshake();
            handshake.get(PROMPTLY.toMillis(), TimeUnit.MILLISECONDS);
            Thread.startVirtualThread(this::drain);
        }

        static Connection open() throws Exception {
            var listener = ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            var rawClient = new Socket();
            rawClient.connect(listener.getLocalAddress());
            return new Connection(listener, rawClient, listener.accept());
        }

        private void drain() {
            try {
                client.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
            } catch (IOException _) {
                // the server refused the renegotiation, or the test closed the connection
            }
        }

        /** The client starts a new handshake on the established TLS 1.2 session; it waits aside for an answer. */
        void renegotiate() {
            Thread.startVirtualThread(() -> {
                try {
                    client.startHandshake();
                } catch (IOException _) {
                    // the server refuses it
                }
            });
        }

        int read() {
            try {
                return ssl.read(ByteBuffer.allocate(64 * 1024));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        void writeResponse() {
            try {
                ByteBuffer response = ByteBuffer.allocate(32 * 1024);
                while (response.hasRemaining()) {
                    ssl.write(response);
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        @Override
        public void close() throws IOException {
            try (listener;
                    rawClient;
                    serverChannel) {
                ssl.abort();
            }
        }
    }
}
