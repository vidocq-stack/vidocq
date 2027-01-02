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
package io.vidocq.transport.chappe.api;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ServiceLoader;
import java.util.function.Predicate;

import javax.net.ssl.SSLContext;

/**
 * HTTP server — entry point for starting and stopping the server.
 * <p>
 * Implements {@link AutoCloseable} to support {@code try-with-resources}.
 *
 * <pre>{@code
 * try (var server = Server.builder()
 *         .port(8080)
 *         .handler(myRouter)
 *         .build()) {
 *     server.start();
 *     // The server handles requests...
 * } // stop() called automatically
 * }</pre>
 */
public interface Server extends AutoCloseable {

    /** Starts the server (bind + accept). Non-blocking. */
    void start();

    /** Gracefully stops the server (drains active connections). */
    void stop();

    /** Equivalent to {@link #stop()}. */
    @Override
    default void close() {
        stop();
    }

    /** {@code true} if the server is running. */
    boolean isRunning();

    /** Actual port the server is listening on (useful with port 0). */
    int port();

    /** Full local address of the server. */
    InetSocketAddress localAddress();

    /** Server configuration. */
    ServerConfig config();

    /** Creates a new builder via {@link ServiceLoader} ({@link ServerProvider}). */
    static Builder builder() {
        return ServiceLoader.load(ServerProvider.class)
                .findFirst()
                .orElseThrow(
                        () -> new IllegalStateException("No ServerProvider found — add chappe-core to the module path"))
                .newBuilder();
    }

    /** Fluent builder for configuring and constructing a {@link Server}. */
    interface Builder {

        Builder port(int port);

        Builder host(String host);

        Builder handler(Handler handler);

        Builder backlog(int backlog);

        /**
         * Bound on each blocking read of a request body, HTTP/1.1 or HTTP/2 (default: 30s), and on the
         * whole HTTP/1.1 request head from its first byte, each chunked framing element and the drain of
         * an unread body; see {@link ServerConfig#readTimeout()}. {@link Duration#ZERO} or a negative
         * value disables it.
         */
        Builder readTimeout(Duration timeout);

        /**
         * Bound on a single blocking write — how long the socket may refuse to accept
         * bytes we are trying to send. Does not bound idle time on a response with
         * nothing in flight (e.g. gaps between Server-Sent Events); see {@link
         * ServerConfig#writeTimeout()}. {@link Duration#ZERO} or a negative value means no bound
         * for responses; the writes of a TLS close stay bounded (2 s).
         */
        Builder writeTimeout(Duration timeout);

        /**
         * Idle timeout before closing the connection; also the total deadline of the whole TLS
         * handshake. Use a positive value: zero or negative removes the handshake deadline but
         * does not disable the idle bound. See {@link ServerConfig#idleTimeout()}.
         */
        Builder idleTimeout(Duration timeout);

        Builder maxRequestSize(long bytes);

        Builder maxHeaderSize(int bytes);

        /**
         * Most bytes of a request body the handler left unread that the server reads and discards
         * to keep an HTTP/1.1 connection (default: 1 MiB), starting no read once {@code readTimeout}
         * has passed since the drain started. Past either the connection is closed instead.
         * {@code 0} closes the connection whenever a body was left unread.
         *
         * @throws IllegalArgumentException if {@code bytes} is negative
         */
        Builder maxDrainSize(long bytes);

        /**
         * Configures TLS with the given {@link SSLContext}; clients are not asked for a
         * certificate. Same as {@code tls(sslContext, ClientAuth.NONE)}.
         */
        default Builder tls(SSLContext sslContext) {
            return tls(sslContext, ClientAuth.NONE);
        }

        /**
         * Configures TLS with the given {@link SSLContext} and client certificate mode. The
         * mode applies to every connection of this listener; the context's trust managers
         * validate the client certificate. {@link #build()} fails with an
         * {@link IllegalArgumentException} when {@code clientAuth} is not {@link ClientAuth#NONE}
         * and {@code sslContext} is {@code null}.
         *
         * @throws NullPointerException if {@code clientAuth} is {@code null}
         */
        Builder tls(SSLContext sslContext, ClientAuth clientAuth);

        /** ALPN protocols to negotiate (default: {@code ["h2", "http/1.1"]}). */
        Builder alpnProtocols(String... protocols);

        /** Drain delay before forced closure on stop (default: 30s). */
        Builder shutdownGracePeriod(Duration duration);

        /**
         * Whether responses carry Chappe's version and build: {@code Server: Chappe/<version>+<commit> (<build
         * time>)}, and {@code X-Chappe-Build} with the same value, a name reverse proxies leave alone. Off by
         * default: responses then say {@code Server: Chappe} and nothing more, so that a public server does not
         * tell which version to aim at. Turn it on to identify a binary behind a proxy, not on a server the
         * internet reaches.
         */
        Builder exposeBuildInfo(boolean expose);

        /**
         * Most connections the server handles at once (default: {@value ServerConfig#DEFAULT_MAX_CONNECTIONS}); at the
         * limit it accepts no more until one ends, and clients wait in the TCP backlog. {@value
         * ServerConfig#UNLIMITED_CONNECTIONS} for no limit. See {@link ServerConfig#maxConnections()}.
         *
         * <p>The default implementation throws {@link UnsupportedOperationException}: a builder of another provider
         * that predates the setting does not support it.
         *
         * @throws IllegalArgumentException if {@code max} is {@code 0} or below {@value
         *     ServerConfig#UNLIMITED_CONNECTIONS}
         */
        default Builder maxConnections(int max) {
            throw new UnsupportedOperationException(
                    "maxConnections is not supported by " + getClass().getName());
        }

        /**
         * Most connections one client address holds at once (default: {@value
         * ServerConfig#DEFAULT_MAX_CONNECTIONS_PER_ADDRESS}); past it the server closes each new connection of that
         * address once accepted, so that one host cannot take every slot of {@code maxConnections}. {@value
         * ServerConfig#UNLIMITED_CONNECTIONS} for no limit, as behind a reverse proxy that carries every client. See
         * {@link ServerConfig#maxConnectionsPerAddress()}.
         *
         * <p>The default implementation throws {@link UnsupportedOperationException}: a builder of another provider
         * that predates the setting does not support it.
         *
         * @throws IllegalArgumentException if {@code max} is {@code 0} or below {@value
         *     ServerConfig#UNLIMITED_CONNECTIONS}
         */
        default Builder maxConnectionsPerAddress(int max) {
            throw new UnsupportedOperationException(
                    "maxConnectionsPerAddress is not supported by " + getClass().getName());
        }

        /**
         * How the connections are shared between the clients that hold many: the ceilings of the IPv6 /56 and /48
         * prefixes, and how each ceiling shrinks as the server nears {@code maxConnections} (default: {@link
         * ConnectionShares#DEFAULT}). See {@link ConnectionShares}.
         *
         * <p>The default implementation throws {@link UnsupportedOperationException}: a builder of another provider
         * that predates the setting does not support it.
         */
        default Builder connectionShares(ConnectionShares shares) {
            throw new UnsupportedOperationException(
                    "connectionShares is not supported by " + getClass().getName());
        }

        /**
         * Most files the server holds open at once to send them (default: {@value
         * ServerConfig#DEFAULT_MAX_OPEN_FILES}), from the moment a handler opens one for its response ({@link
         * Request#openFiles()}, as {@code StaticFileHandler} does) to the end of its body: a request past it gets
         * {@code 503}. {@value ServerConfig#UNLIMITED_CONNECTIONS} for no limit. See {@link
         * ServerConfig#maxOpenFiles()}.
         *
         * <p>The default implementation throws {@link UnsupportedOperationException}: a builder of another provider
         * that predates the setting does not support it.
         *
         * @throws IllegalArgumentException if {@code max} is {@code 0} or below {@value
         *     ServerConfig#UNLIMITED_CONNECTIONS}
         */
        default Builder maxOpenFiles(int max) {
            throw new UnsupportedOperationException(
                    "maxOpenFiles is not supported by " + getClass().getName());
        }

        /**
         * The client addresses {@code maxConnectionsPerAddress} does not apply to: the reverse proxies in front of the
         * server, whose address carries every client they forward (default: none). Their connections still count
         * against {@code maxConnections}; every other client keeps its limit. Tested on the address of each connection
         * accepted, on the accept thread: keep it cheap. Not part of {@link ServerConfig}.
         *
         * <p>The default implementation throws {@link UnsupportedOperationException}: a builder of another provider
         * that predates the setting does not support it.
         *
         * @throws NullPointerException if {@code addresses} is {@code null}
         */
        default Builder exemptFromAddressLimit(Predicate<InetAddress> addresses) {
            throw new UnsupportedOperationException(
                    "exemptFromAddressLimit is not supported by " + getClass().getName());
        }

        /**
         * Over HTTP/2, the receive window of a connection in bytes (default: {@value
         * ServerConfig#DEFAULT_HTTP2_CONNECTION_WINDOW}, 1 MiB): the request body a client may send on all its streams
         * together before the application reads it. From {@value ServerConfig#MIN_HTTP2_WINDOW} to {@value
         * ServerConfig#MAX_HTTP2_WINDOW}, and at least the stream window, which {@link #build()} checks. See {@link
         * ServerConfig#http2ConnectionWindow()}.
         *
         * <p>The default implementation throws {@link UnsupportedOperationException}: a builder of another provider
         * that predates the setting does not support it.
         *
         * @throws IllegalArgumentException if {@code bytes} is below {@value ServerConfig#MIN_HTTP2_WINDOW}
         */
        default Builder http2ConnectionWindow(int bytes) {
            throw new UnsupportedOperationException(
                    "http2ConnectionWindow is not supported by " + getClass().getName());
        }

        /**
         * Over HTTP/2, the receive window of each stream in bytes (default: {@value
         * ServerConfig#DEFAULT_HTTP2_STREAM_WINDOW}, 512 KiB), announced to the client as {@code
         * SETTINGS_INITIAL_WINDOW_SIZE}. From {@value ServerConfig#MIN_HTTP2_WINDOW} to {@value
         * ServerConfig#MAX_HTTP2_WINDOW}, and at most the connection window, which {@link #build()} checks. See {@link
         * ServerConfig#http2StreamWindow()}.
         *
         * <p>The default implementation throws {@link UnsupportedOperationException}: a builder of another provider
         * that predates the setting does not support it.
         *
         * @throws IllegalArgumentException if {@code bytes} is below {@value ServerConfig#MIN_HTTP2_WINDOW}
         */
        default Builder http2StreamWindow(int bytes) {
            throw new UnsupportedOperationException(
                    "http2StreamWindow is not supported by " + getClass().getName());
        }

        /**
         * Over HTTP/2, how long a gRPC call waits for the next DATA of its request while nothing moved on its stream
         * in either direction (default: 5 minutes). {@link Duration#ZERO} or a negative value: no bound. See {@link
         * ServerConfig#streamIdleTimeout()}.
         *
         * <p>The default implementation throws {@link UnsupportedOperationException}: a builder of another provider
         * that predates the setting does not support it.
         */
        default Builder streamIdleTimeout(Duration timeout) {
            throw new UnsupportedOperationException(
                    "streamIdleTimeout is not supported by " + getClass().getName());
        }

        /**
         * Whether a plain HTTP connection that opens with the HTTP/2 connection preface ({@code PRI * HTTP/2.0}, h2c
         * with prior knowledge) is served as HTTP/2 (default: {@code true}). {@code false} closes such a connection
         * before anything is written, and serves every other plain connection as HTTP/1.x: the HTTP/2 code is then
         * reachable over TLS only. It does not touch TLS, where {@link ServerConfig#alpnProtocols()} decides. Not part
         * of {@link ServerConfig}.
         *
         * <p>The default implementation throws {@link UnsupportedOperationException}: a builder of another provider
         * that predates the setting does not support it.
         */
        default Builder http2Cleartext(boolean enabled) {
            throw new UnsupportedOperationException(
                    "http2Cleartext is not supported by " + getClass().getName());
        }

        Server build();
    }
}
