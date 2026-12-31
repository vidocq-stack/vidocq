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
package io.vidocq.transport.chappe.http;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritableByteChannel;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.http.internal.ClientTls;
import io.vidocq.transport.chappe.http.internal.SetupWatchdog;

/**
 * A connection a client of Chappe opened, with the bounds the server puts on its own: each write by {@code
 * writeTimeout}, the reads that must progress by {@code readTimeout}, each by closing the connection. TLS goes through
 * the same {@link SslHandler}.
 */
public final class ClientTransport {

    private static final int DRAIN_BUFFER = 8 * 1024;

    private final SocketChannel socket;
    private final Duration readTimeout;
    private final Duration writeTimeout;
    /** {@code null} in clear. */
    private SslHandler tls;

    /** Bounds the writes, and the wait for the end of the connection ({@link #boundEnd()}). */
    private final ConnectionWatchdog watchdog = new ConnectionWatchdog(this::closeNow);

    /** Bounds the reads of {@link #boundedReadChannel}: the other's read side may be armed meanwhile. */
    private final ConnectionWatchdog readWatchdog = new ConnectionWatchdog(this::closeNow);

    private final AtomicBoolean endBounded = new AtomicBoolean();

    private ClientTransport(SocketChannel socket, Duration readTimeout, Duration writeTimeout) {
        this.socket = socket;
        this.readTimeout = readTimeout;
        this.writeTimeout = writeTimeout;
    }

    /**
     * Connects to {@code host}, the resolution of its name included, within {@code connectTimeout}.
     *
     * @throws java.net.SocketTimeoutException if it takes longer
     * @throws IOException if the host is unknown, or nobody listens
     */
    public static ClientTransport connect(
            String host, int port, Duration connectTimeout, Duration readTimeout, Duration writeTimeout)
            throws IOException {
        var socket = SocketChannel.open();
        var setup = SetupWatchdog.start(socket, connectTimeout, "The connection to " + host + " port " + port);
        boolean connected = false;
        try {
            socket.setOption(StandardSocketOptions.TCP_NODELAY, true);
            socket.setOption(StandardSocketOptions.SO_KEEPALIVE, true);
            socket.connect(new InetSocketAddress(setup.resolve(host, InetAddress::getByName), port));
            setup.done();
            connected = true;
            return new ClientTransport(socket, readTimeout, writeTimeout);
        } catch (IOException | RuntimeException e) {
            setup.failed(e);
            throw e;
        } finally {
            if (!connected) socket.close();
        }
    }

    /**
     * Runs the TLS handshake: the certificate of the server must be trusted by {@code context} and name {@code host}.
     * The caller bounds it, by closing this connection with {@link #abort()}.
     *
     * @param protocol the one protocol ALPN offers
     */
    public void secure(SSLContext context, String host, int port, String protocol) throws IOException {
        var engine = context.createSSLEngine(host, port);
        engine.setUseClientMode(true);
        engine.setSSLParameters(ClientTls.verifying(engine.getSSLParameters(), host, protocol));
        var handler = new SslHandler(socket, engine, writeTimeout);
        handler.doHandshake();
        tls = handler;
    }

    public InetSocketAddress remoteAddress() throws IOException {
        return (InetSocketAddress) socket.getRemoteAddress();
    }

    public InetSocketAddress localAddress() throws IOException {
        return (InetSocketAddress) socket.getLocalAddress();
    }

    /** Where the server's bytes come from, unbounded. */
    public ReadableByteChannel readChannel() {
        return tls == null ? socket : tls;
    }

    /** {@link #readChannel()} with each read bounded by {@code readTimeout}; {@code what} names it in the failure. */
    public ReadableByteChannel boundedReadChannel(String what) {
        return TimedReadChannel.of(readChannel(), readWatchdog, readTimeout, what);
    }

    /** Where this side's bytes go, each write bounded by {@code writeTimeout}; one thread writes at a time. */
    public WritableByteChannel writeChannel() {
        return TimedWriteChannel.of(tls == null ? socket : tls, watchdog, writeTimeout);
    }

    /** Closes the connection within {@code readTimeout} from the first call, whatever the server still sends. */
    public void boundEnd() {
        long timeout = ConnectionWatchdog.nanos(readTimeout);
        if (timeout > 0 && endBounded.compareAndSet(false, true)) watchdog.armRead(timeout);
    }

    /**
     * Waits for the server to close the connection, dropping what it still sends, no longer than {@link #boundEnd()}
     * says, then closes this side.
     */
    public void closeAfterServer() throws IOException {
        boundEnd();
        var dropped = ByteBuffer.allocate(DRAIN_BUFFER);
        try {
            while (readChannel().read(dropped.clear()) >= 0) {
                // whatever follows the end of the session
            }
        } catch (IOException _) {
            // the connection is gone, or its time is over: closed below either way
        } finally {
            stopWatchdogs();
            closeNow();
        }
    }

    /** Closes the connection at once, sending nothing and waiting for no write. */
    public void abort() throws IOException {
        stopWatchdogs();
        socket.close();
    }

    private void stopWatchdogs() {
        watchdog.stop();
        readWatchdog.stop();
    }

    /** Closes the connection, over TLS with its close_notify. */
    private void closeNow() throws IOException {
        Closeable connection = tls == null ? socket : tls;
        connection.close();
    }
}
