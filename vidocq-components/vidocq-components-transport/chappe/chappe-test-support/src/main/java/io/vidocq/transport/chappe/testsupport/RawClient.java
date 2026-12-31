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
package io.vidocq.transport.chappe.testsupport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * A client that does what a well-behaved HTTP client does not, in cleartext or over TLS: it sends part of a request,
 * stops reading, or resets the connection. It writes the bytes it is given and knows nothing of HTTP but the end of a
 * response head.
 *
 * <p>Its socket timeout is no bound a test measures: it only keeps a server that never answers from hanging a build.
 */
public final class RawClient implements AutoCloseable {

    private static final int GUARD_MILLIS = 60_000;

    private final Socket transport;
    private final Socket stream; // the transport itself in cleartext, the TLS socket over it otherwise

    private RawClient(Socket transport, Socket stream) {
        this.transport = transport;
        this.stream = stream;
    }

    /** Connects in cleartext. */
    public static RawClient connect(int port) throws IOException {
        return connect(port, 0);
    }

    /**
     * Connects in cleartext.
     *
     * @param receiveBuffer the {@code SO_RCVBUF} asked for, or {@code 0} to leave the system's: a small one fills soon
     *     once this client stops reading
     */
    public static RawClient connect(int port, int receiveBuffer) throws IOException {
        Socket transport = open(port, receiveBuffer);
        return new RawClient(transport, transport);
    }

    /**
     * Connects over TLS and completes the handshake.
     *
     * @param protocol the one protocol offered by ALPN, {@code http/1.1} or {@code h2}
     * @param receiveBuffer as in {@link #connect(int, int)}
     */
    public static RawClient connectTls(int port, SSLContext context, String protocol, int receiveBuffer)
            throws IOException {
        Socket transport = open(port, receiveBuffer);
        // Not closed with the TLS socket: a reset closes the transport alone, without a close_notify.
        var tls = (SSLSocket) context.getSocketFactory()
                .createSocket(transport, InetAddress.getLoopbackAddress().getHostAddress(), port, false);
        try {
            var parameters = tls.getSSLParameters();
            parameters.setApplicationProtocols(new String[] {protocol});
            tls.setSSLParameters(parameters);
            tls.startHandshake();
            return new RawClient(transport, tls);
        } catch (IOException | RuntimeException e) {
            tls.close();
            transport.close();
            throw e;
        }
    }

    private static Socket open(int port, int receiveBuffer) throws IOException {
        var socket = new Socket();
        try {
            // Before connect: the receive buffer sizes the TCP window.
            if (receiveBuffer > 0) socket.setReceiveBufferSize(receiveBuffer);
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), GUARD_MILLIS);
            socket.setSoTimeout(GUARD_MILLIS);
            socket.setTcpNoDelay(true);
            return socket;
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** The socket the protocol runs on: the TLS socket over TLS. */
    public Socket socket() {
        return stream;
    }

    /** Sends {@code text} as US-ASCII and flushes it. */
    public void send(String text) throws IOException {
        send(text.getBytes(StandardCharsets.US_ASCII));
    }

    /** Sends {@code bytes} and flushes them. */
    public void send(byte[] bytes) throws IOException {
        OutputStream out = stream.getOutputStream();
        out.write(bytes);
        out.flush();
    }

    /** Reads up to the empty line that ends a head, or up to the end of the stream; nothing past it is consumed. */
    public String readHead() throws IOException {
        InputStream in = stream.getInputStream();
        var head = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        while (matched < 4 && (b = in.read()) != -1) {
            head.write(b);
            matched = (b == '\r' || b == '\n') ? matched + 1 : 0;
        }
        return head.toString(StandardCharsets.US_ASCII);
    }

    /**
     * Reads, and drops, everything until the server ends the connection, by a close or a reset.
     *
     * @return what was read, as US-ASCII, cut after its first 4 KiB
     * @throws SocketTimeoutException if the server ends nothing
     */
    public String readToEnd() throws IOException {
        var start = new ByteArrayOutputStream();
        var chunk = new byte[8192];
        try {
            InputStream in = stream.getInputStream();
            for (int n = in.read(chunk); n >= 0; n = in.read(chunk)) {
                start.write(chunk, 0, Math.clamp(4096L - start.size(), 0, n));
            }
        } catch (SocketTimeoutException e) {
            throw e;
        } catch (IOException _) {
            // a reset, or a TLS stream cut without its close_notify: ended all the same
        }
        return start.toString(StandardCharsets.US_ASCII);
    }

    /** Resets the connection: a TCP {@code RST}, and over TLS no {@code close_notify} first. */
    public void reset() throws IOException {
        transport.setSoLinger(true, 0);
        transport.close();
    }

    @Override
    public void close() throws IOException {
        // The transport alone: closing a TLS socket first would write, and may wait for a peer that reads no more.
        transport.close();
    }
}
