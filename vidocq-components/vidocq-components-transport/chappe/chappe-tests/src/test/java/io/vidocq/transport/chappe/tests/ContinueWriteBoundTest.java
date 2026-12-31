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
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketOption;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.spi.SelectorProvider;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;

import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.ConnectionInfo;
import io.vidocq.transport.chappe.http.HttpConnection;
import io.vidocq.transport.chappe.http.SslHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * BUG-20261203-24: the {@code 100 Continue} of an HTTP/1.1 request is written through the connection's
 * watchdog, bounded by {@code writeTimeout} as every other write. It used to be a raw channel write: a client
 * that pipelines requests with {@code Expect: 100-continue} and never reads filled the server's send buffer, and
 * the connection's thread stayed blocked in that write for good, whatever the timeouts.
 *
 * <p>A full send buffer is modelled by a channel whose writes park until it is closed, as a blocked socket write
 * does: the stall falls on the {@code 100 Continue} every time, where a real socket stalls on whichever write meets
 * the full buffer. {@code idleTimeout} and {@code readTimeout} are far above {@code writeTimeout}, so a connection
 * that ends in time ended by the write bound.
 */
class ContinueWriteBoundTest {

    private static final Duration WRITE_TIMEOUT = Duration.ofMillis(300);
    private static final Duration LONG = Duration.ofSeconds(60);
    /** How long the connection may take to end once the write stalled: far above the bound, below the others. */
    private static final Duration PROMPTLY = Duration.ofSeconds(15);

    private static final String EXPECTING_A_BODY =
            "POST / HTTP/1.1\r\nHost: localhost\r\nExpect: 100-continue\r\nContent-Length: 5\r\n\r\n";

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

    // --- The write of 100 Continue is bounded ----------------------------------------------------

    @Test
    void aStalledContinueWriteIsCutAtTheWriteTimeout() throws Exception {
        try (var listener = listener();
                var client = new Socket(
                        InetAddress.getLoopbackAddress(), listener.socket().getLocalPort());
                var accepted = new StallingChannel(listener.accept())) {
            send(client.getOutputStream(), EXPECTING_A_BODY);
            accepted.stallWrites();
            var handled = new AtomicBoolean();
            var connection = new HttpConnection(accepted, handler(handled), config(null));

            assertEndsPromptly(connection::run, accepted, handled);
        }
    }

    @Test
    void aStalledContinueWriteOverTlsIsCutAtTheWriteTimeout() throws Exception {
        try (var listener = listener();
                var client = (SSLSocket) clientContext
                        .getSocketFactory()
                        .createSocket("127.0.0.1", listener.socket().getLocalPort());
                var accepted = new StallingChannel(listener.accept())) {
            client.setSoTimeout((int) PROMPTLY.toMillis());
            SSLEngine engine = serverContext.createSSLEngine();
            engine.setUseClientMode(false);
            var ssl = new SslHandler(accepted, engine, WRITE_TIMEOUT);
            var handshake = CompletableFuture.runAsync(() -> handshake(ssl), Thread::startVirtualThread);
            client.startHandshake();
            handshake.get(PROMPTLY.toMillis(), TimeUnit.MILLISECONDS);

            send(client.getOutputStream(), EXPECTING_A_BODY);
            accepted.stallWrites();
            var handled = new AtomicBoolean();
            var connection = new HttpConnection(
                    HttpConnection.Channels.of(ssl),
                    ConnectionInfo.of(accepted, ssl.tlsInfo()),
                    handler(handled),
                    config(serverContext),
                    null,
                    null);

            assertEndsPromptly(connection::run, accepted, handled);
        }
    }

    // --- When 100 Continue is sent (RFC 9110 §10.1.1) -------------------------------------------

    @Test
    void aContinueStillPrecedesAnExpectedBody() throws IOException {
        int port = startEchoServer();
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout((int) PROMPTLY.toMillis());
            send(socket.getOutputStream(), EXPECTING_A_BODY);
            InputStream in = socket.getInputStream();
            assertEquals("HTTP/1.1 100 Continue\r\n\r\n", readHead(in));
            send(socket.getOutputStream(), "hello");
            assertTrue(readHead(in).startsWith("HTTP/1.1 200"), "the final response follows the body");
        }
    }

    @Test
    void noContinueForARequestWithoutBody() throws IOException {
        int port = startEchoServer();
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout((int) PROMPTLY.toMillis());
            send(socket.getOutputStream(), "GET / HTTP/1.1\r\nHost: localhost\r\nExpect: 100-continue\r\n\r\n");
            assertTrue(
                    readHead(socket.getInputStream()).startsWith("HTTP/1.1 200"),
                    "no content follows: the final response comes first");
        }
    }

    @Test
    void noContinueForAnHttp10Request() throws IOException {
        int port = startEchoServer();
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout((int) PROMPTLY.toMillis());
            // An HTTP/1.0 client does not wait for 100 Continue: it sends its body at once.
            send(
                    socket.getOutputStream(),
                    "POST / HTTP/1.0\r\nHost: localhost\r\nExpect: 100-continue\r\nContent-Length: 5\r\n\r\nhello");
            assertTrue(
                    readHead(socket.getInputStream()).startsWith("HTTP/1.1 200"),
                    "an HTTP/1.0 expectation is ignored: the final response comes first");
        }
    }

    // -------------------------------------------------------------------------------------------

    /**
     * Runs the connection and asserts that its stalled write ended it within {@link #PROMPTLY}, before the
     * handler ran: the {@code 100 Continue} is written before it.
     */
    private static void assertEndsPromptly(Runnable connection, StallingChannel accepted, AtomicBoolean handled)
            throws InterruptedException {
        Thread thread = Thread.ofVirtual().name("connection-under-test").start(connection);
        try {
            assertTrue(thread.join(PROMPTLY), "the connection is still blocked in its write of 100 Continue");
            assertTrue(accepted.stalled(), "a write stalled");
            assertFalse(accepted.isOpen(), "the connection is closed");
            assertFalse(handled.get(), "the handler never ran: the stall was the write of 100 Continue");
        } finally {
            accepted.release(); // a connection that failed the test must not stay parked
        }
    }

    private static void handshake(SslHandler ssl) {
        try {
            ssl.doHandshake(PROMPTLY);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Handler handler(AtomicBoolean handled) {
        return _ -> {
            handled.set(true);
            return Response.ok("ok");
        };
    }

    private static ServerSocketChannel listener() throws IOException {
        var listener = ServerSocketChannel.open();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        return listener;
    }

    /** The default configuration, with a short {@code writeTimeout} and long read and idle bounds. */
    private static ServerConfig config(SSLContext sslContext) {
        ServerConfig d = ServerConfig.DEFAULT;
        return new ServerConfig(
                d.host(),
                d.port(),
                d.backlog(),
                LONG,
                WRITE_TIMEOUT,
                LONG,
                d.maxRequestSize(),
                d.maxHeaderSize(),
                d.maxDrainSize(),
                sslContext,
                ClientAuth.NONE,
                d.alpnProtocols(),
                d.shutdownGracePeriod(),
                false);
    }

    private int startEchoServer() {
        server = Server.builder()
                .host("127.0.0.1")
                .port(0)
                .handler(req -> {
                    try {
                        byte[] body = req.body() == null
                                ? new byte[0]
                                : req.body().asInputStream().readAllBytes();
                        return Response.ok(new String(body, StandardCharsets.US_ASCII));
                    } catch (IOException e) {
                        return Response.ok("failed: " + e);
                    }
                })
                .build();
        server.start();
        return server.port();
    }

    private static void send(OutputStream out, String data) throws IOException {
        out.write(data.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** Reads up to the end of one head, {@code CRLF CRLF} included. */
    private static String readHead(InputStream in) throws IOException {
        var head = new StringBuilder();
        int b;
        while (!head.toString().endsWith("\r\n\r\n") && (b = in.read()) != -1) {
            head.append((char) b);
        }
        return head.toString();
    }

    /**
     * A socket channel whose writes, once {@link #stallWrites()} is called, park until it is closed, then fail
     * with {@link AsynchronousCloseException}: a socket write blocked on a peer that does not read, woken by a
     * close.
     */
    private static final class StallingChannel extends SocketChannel {
        private final SocketChannel delegate;
        private final CountDownLatch closed = new CountDownLatch(1);
        private volatile boolean stall;
        private volatile boolean stalled;

        StallingChannel(SocketChannel delegate) {
            super(SelectorProvider.provider());
            this.delegate = delegate;
        }

        void stallWrites() {
            stall = true;
        }

        boolean stalled() {
            return stalled;
        }

        void release() {
            closed.countDown();
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            if (stall) awaitClose();
            return delegate.write(src);
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
            if (stall) awaitClose();
            return delegate.write(srcs, offset, length);
        }

        private void awaitClose() throws IOException {
            stalled = true;
            try {
                closed.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                throw new ClosedByInterruptException();
            }
            throw new AsynchronousCloseException();
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            return delegate.read(dst);
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            return delegate.read(dsts, offset, length);
        }

        @Override
        protected void implCloseSelectableChannel() throws IOException {
            closed.countDown();
            delegate.close();
        }

        @Override
        protected void implConfigureBlocking(boolean block) throws IOException {
            delegate.configureBlocking(block);
        }

        @Override
        public SocketChannel bind(SocketAddress local) throws IOException {
            delegate.bind(local);
            return this;
        }

        @Override
        public <T> SocketChannel setOption(SocketOption<T> name, T value) throws IOException {
            delegate.setOption(name, value);
            return this;
        }

        @Override
        public <T> T getOption(SocketOption<T> name) throws IOException {
            return delegate.getOption(name);
        }

        @Override
        public Set<SocketOption<?>> supportedOptions() {
            return delegate.supportedOptions();
        }

        @Override
        public SocketChannel shutdownInput() throws IOException {
            delegate.shutdownInput();
            return this;
        }

        @Override
        public SocketChannel shutdownOutput() throws IOException {
            delegate.shutdownOutput();
            return this;
        }

        @Override
        public Socket socket() {
            return delegate.socket();
        }

        @Override
        public boolean isConnected() {
            return delegate.isConnected();
        }

        @Override
        public boolean isConnectionPending() {
            return delegate.isConnectionPending();
        }

        @Override
        public boolean connect(SocketAddress remote) throws IOException {
            return delegate.connect(remote);
        }

        @Override
        public boolean finishConnect() throws IOException {
            return delegate.finishConnect();
        }

        @Override
        public SocketAddress getRemoteAddress() throws IOException {
            return delegate.getRemoteAddress();
        }

        @Override
        public SocketAddress getLocalAddress() throws IOException {
            return delegate.getLocalAddress();
        }
    }
}
