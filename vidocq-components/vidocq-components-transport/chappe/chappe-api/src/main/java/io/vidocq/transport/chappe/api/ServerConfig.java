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

import java.time.Duration;
import java.util.List;
import java.util.Objects;

import javax.net.ssl.SSLContext;

/**
 * Immutable HTTP server configuration.
 *
 * @param host listen address (default: {@code "0.0.0.0"})
 * @param port listen port (default: {@code 8080}). {@code 0} asks for an ephemeral port: the
 *     configuration keeps {@code 0} and the bound port is read from {@code Server.port()} once the
 *     server has started. On a specific host the kernel picks the port when the listener binds, with
 *     no race; on a wildcard host (such as the default {@code 0.0.0.0}) a free loopback port is
 *     probed first and a rare lost race is repaired by retrying the bind
 * @param backlog TCP backlog size (default: {@code 1024})
 * @param readTimeout bound on the blocking reads of a request body (default: 30s). Over HTTP/1.1
 *     it bounds the socket reads of the body's data as a whole as far as they make no progress: they
 *     may wait that long in all while the body brings fewer than 1 KiB, each 1 KiB received giving them
 *     the whole timeout again; past it, the read throws {@link java.net.SocketTimeoutException} and the
 *     connection is closed; over TLS a read waits for a whole TLS record (up to 16 KiB), so each
 *     record must arrive within it. Over HTTP/2 it bounds the waits for the stream's DATA as a whole:
 *     the body reader may wait that long in all while the body brings it fewer than 1 KiB, each 1 KiB
 *     received giving it the whole timeout again; past it the read throws {@link
 *     java.net.SocketTimeoutException}, and, if the request body has not ended, the stream is reset
 *     once the response is sent. A call the router sends to a gRPC
 *     handler ({@code Router.grpc}), or to a gRPC-Web handler ({@code Router.grpcWeb}) in binary
 *     mode, is exempt, so a client or bidi streaming call may pause, bounded by {@code
 *     streamIdleTimeout} instead; a gRPC-Web call in text mode,
 *     whose whole body is read at once, is not. A gRPC content-type on a request to any other
 *     handler exempts nothing. Over HTTP/2 it also bounds
 *     a frame once begun, and a header block (HEADERS then CONTINUATION) from its first frame: past
 *     it the whole connection is closed, gRPC calls included.
 *     Over HTTP/1.1, plaintext and TLS, it also bounds the request head (request line and headers) as a
 *     whole, from its first byte: a head that has not arrived whole by then closes the connection,
 *     without a response. Each framing element of a chunked body (the line end after a chunk's data,
 *     a chunk-size line with its extensions, the trailer section), which brings the handler no data,
 *     is bounded as a whole too, from when the server starts reading it: past it the handler's read
 *     throws {@link java.net.SocketTimeoutException}. The drain of a body the handler left unread
 *     starts no read once it has passed since the drain started, each read keeping its own bound, so
 *     the drain ends within twice the timeout; the connection then closes after the response,
 *     gracefully when the client keeps sending.
 *     Zero or negative disables it; a value too large for nanoseconds in a {@code long} is saturated
 *     (about 73 years). The wait for a next request is bounded by {@code idleTimeout}
 *     instead.
 * @param writeTimeout bound on a single blocking {@code channel.write()} call — how
 *     long the socket may refuse to accept bytes we are trying to send before the
 *     connection is considered dead (default: 30s). While a write waits, it is tried again every
 *     quarter of the timeout, at most every second, so that it measures the client's progress and
 *     not the kernel's wake-ups: Linux tells a write parked on a full socket that it may go on only
 *     once about a third of the send buffer drained (1.4 MiB on loopback), which cut a client that
 *     read steadily but slower than that per timeout. A write the socket takes a byte of within the
 *     timeout, less one such period, goes on; a client that reads nothing is cut at the timeout. The
 *     client's kernel itself lets bytes through in steps of its receive window (128 KiB measured on
 *     Linux loopback), so a client is never cut while it reads one such step per timeout: about
 *     4.4 KiB/s at 30s, where it needed about 47 KiB/s. This is <strong>not</strong> an
 *     inactivity/idle bound on the response: {@code write} is only invoked — and only
 *     timed — while there is data to send, so a streamed response (e.g. Server-Sent
 *     Events) with long idle gaps between events, and no bytes in flight, is never
 *     affected by this timeout, however long the gap. Use {@code idleTimeout} to bound
 *     connection inactivity instead. It bounds each write of an upgraded connection too
 *     ({@link ConnectionUpgrade}), which it closes on expiry. On HTTP/2 it bounds each write of a flushed frame
 *     buffer (up to 16 KiB), and on expiry the whole multiplexed connection is closed, with
 *     every stream on it. On HTTP/2 it also bounds each wait for a flow-control window the
 *     client keeps closed, the HTTP/2 form of a client that does not read: past it, a stream
 *     window still closed resets that stream ({@code RST_STREAM(CANCEL)}), and a connection
 *     window still closed ends the connection ({@code GOAWAY(ENHANCE_YOUR_CALM)}). A stream may
 *     wait that long in all while it sends fewer than 1 KiB and none of its writes goes through
 *     without waiting, and the connection window must be credited 1 KiB in that time while streams
 *     wait for it: a slow client that keeps reading is not cut, one that opens its windows a byte at
 *     a time is. A write that goes through without waiting starts a new wait, so a response of
 *     small writes can be held at about two of its writes per timeout.
 *     Zero or negative: no bound for responses; the writes of a TLS close
 *     (close_notify, the alert of a rejected handshake) stay bounded, by 2 s in that case.
 * @param idleTimeout idle timeout before closing the connection (default: 60s). It also bounds the
 *     whole TLS handshake as one total deadline, not a per-read one: a client that has not
 *     completed its handshake {@code idleTimeout} after the server started it is disconnected.
 *     Over HTTP/2 it bounds a connection that serves no stream, from its preface on: the connection
 *     ends with {@code GOAWAY(NO_ERROR)} {@code idleTimeout} after it started or after its last
 *     stream ended. PING, SETTINGS and other frames that serve no request do not restart it; a
 *     stream whose handler runs holds the connection however long it lasts. Use a positive value.
 *     Zero or negative does not mean "no bound" everywhere: the first read of a cleartext
 *     connection, HTTP/1.1 or h2c, is cut at once, so such a connection may be closed before its
 *     first request; an HTTP/1.1 connection waiting for its next request is closed at once, and
 *     over TLS it may be closed right after the handshake too; the TLS handshake has no deadline; and an HTTP/2 connection that got past
 *     its first read has no idle bound. A very large value is saturated. On a cleartext connection,
 *     the bytes that tell HTTP/2 from HTTP/1.1 must arrive within one {@code idleTimeout} in all.
 * @param maxRequestSize maximum request body size in bytes (default: 10 MiB), on HTTP/1.1 and
 *     HTTP/2. A call routed to a gRPC handler, or to a gRPC-Web handler in binary mode, is not
 *     capped: nothing bounds its total, and each message is bounded only when the handler reads it,
 *     by the receive message size of the gRPC layer. A gRPC-Web call in text mode is capped
 * @param maxHeaderSize maximum header size in bytes (default: 8 KiB). On HTTP/1.1, the raw bytes of
 *     the request header section; past it, {@code 431}. On HTTP/2, it sets the advertised
 *     {@code SETTINGS_MAX_HEADER_LIST_SIZE} to {@code maxHeaderSize + 32 * 100} (11,392 by default),
 *     measured as RFC 9113 §6.5.2 does. A header list past it is still decoded, so the HPACK
 *     context stays intact, and its stream alone gets {@code 431}; trailers past it reset their
 *     stream. The hard caps end the connection with {@code GOAWAY(ENHANCE_YOUR_CALM)}: a header
 *     block of more than {@code max(4 * S, 64 KiB)} encoded bytes, or a list of more than
 *     {@code max(8 * S, 256 KiB)} decoded bytes, where S is the advertised
 *     {@code SETTINGS_MAX_HEADER_LIST_SIZE} above. The HTTP/2 setting is advisory: compliant
 *     clients do not send a larger list.
 * @param maxDrainSize most bytes of a request body the handler left unread that the server reads
 *     and discards to keep an HTTP/1.1 connection (default: 1 MiB), counted in wire bytes: a
 *     chunked body counts its framing and trailers too. The drain also starts no read once {@code
 *     readTimeout} has passed since it started. Past either the connection is closed instead,
 *     and an upgrade is refused. Must be zero or positive
 * @param sslContext SSL/TLS context ({@code null} = cleartext)
 * @param clientAuth whether TLS clients are asked for a certificate (default: {@link ClientAuth#NONE}); anything but {@code NONE} requires an {@code sslContext}
 * @param alpnProtocols negotiated ALPN protocols (default: {@code ["h2", "http/1.1"]})
 * @param shutdownGracePeriod drain timeout before forced shutdown (default: 30s)
 * @param exposeBuildInfo whether responses carry Chappe's version and build, in {@code Server} and in
 *     {@code X-Chappe-Build} (default: {@code false}: {@code Server: Chappe} alone, no {@code X-Chappe-Build}).
 *     The build identifies the binary behind a proxy, and tells an attacker which version to aim at: turn it
 *     on for diagnosis, not on a server the internet reaches
 * @param maxConnections most connections the server handles at once, from the moment it accepts one to the moment it
 *     is closed, whatever its protocol (default: {@value #DEFAULT_MAX_CONNECTIONS}). At the limit the server accepts
 *     no more until one ends: a client then waits in the TCP backlog ({@code backlog}), and the operating system
 *     refuses new ones past it. A {@code WARNING} says so, once a minute at most. {@value #UNLIMITED_CONNECTIONS} for no
 *     limit; {@code 0} and anything below {@value #UNLIMITED_CONNECTIONS} are refused. Keep it below the file
 *     descriptor limit of the process, which {@code accept()} may otherwise reach first. Long-lived connections of one
 *     host cannot fill it alone: {@code maxConnectionsPerAddress} bounds what each client address holds
 * @param streamIdleTimeout over HTTP/2, how long a gRPC call ({@code Router.grpc}, or {@code Router.grpcWeb} in binary
 *     mode), which {@code readTimeout} does not bound, waits for the next DATA of its request while nothing moved on
 *     its stream in either direction (default: 5 minutes). Past it the handler's {@code receive()} throws {@link
 *     java.net.SocketTimeoutException}; the call ends with {@code UNAVAILABLE}, then the stream is reset. Every DATA
 *     frame received or sent on the stream starts it again, PING frames do not, so a streaming call that pauses less
 *     than that, or that sends while its client is silent, is never cut, while a bidi call silent both ways is; a
 *     {@code grpc-timeout} deadline still ends a call when it passes. Zero or negative: no bound
 * @param maxConnectionsPerAddress most connections one client address holds at once, counted against {@code
 *     maxConnections} too (default: {@value #DEFAULT_MAX_CONNECTIONS_PER_ADDRESS}). An IPv4 client is its address, an
 *     IPv6 client its /64 prefix, which one host or one site usually holds whole. Past it the server closes each new
 *     connection of that address as soon as it accepted it, before reading a byte: unlike {@code maxConnections}, the
 *     address is only known once the connection is accepted. A {@code WARNING} naming the address (the /64 of an IPv6
 *     one) says so, once a minute at most, never once per connection. So a host that keeps its connections alive (a
 *     keep-alive request a minute, a trickling HTTP/2 stream, a WebSocket without idle timeout) cannot take every slot
 *     of {@code maxConnections} and keep the other clients out. Every client behind one proxy or NAT shares the proxy's
 *     address: exempt the reverse proxies in front with {@code Server.Builder.exemptFromAddressLimit}, or raise the
 *     limit. {@value #UNLIMITED_CONNECTIONS} for no
 *     limit; {@code 0} and anything below {@value #UNLIMITED_CONNECTIONS} are refused
 * @param connectionShares how the connections are shared between the clients that hold many: the ceilings of the IPv6
 *     /56 and /48 prefixes, and how each ceiling shrinks as the server nears {@code maxConnections} (default: {@link
 *     ConnectionShares#DEFAULT}). See {@link ConnectionShares}
 * @param http2ConnectionWindow over HTTP/2, the receive window of a connection in bytes: how much request body the
 *     server lets a client send on all its streams together before the application reads it (default: {@value
 *     #DEFAULT_HTTP2_CONNECTION_WINDOW}, 1 MiB). The server opens it with a {@code WINDOW_UPDATE} on stream 0 right
 *     after the client's {@code SETTINGS} is acknowledged, and gives it back as the application reads the bodies (or
 *     drops them), not as the {@code DATA} arrives: a connection never holds more unread body bytes than this, however
 *     many streams it opens, and a client that sends past it ends the connection with {@code FLOW_CONTROL_ERROR}. An
 *     upload on one connection cannot exceed about this window per round trip: raise it for a slow wide-area network,
 *     lower it for a server with very many connections (the worst case of memory is this window times {@code
 *     maxConnections}). From {@value #MIN_HTTP2_WINDOW} (the HTTP/2 default, which opens no more) to {@value
 *     #MAX_HTTP2_WINDOW} (RFC 9113 section 6.9.1), and at least {@code http2StreamWindow}
 * @param http2StreamWindow over HTTP/2, the receive window of each stream in bytes, announced to the client as {@code
 *     SETTINGS_INITIAL_WINDOW_SIZE} (default: {@value #DEFAULT_HTTP2_STREAM_WINDOW}, 512 KiB). It bounds what one
 *     stream holds unread, and what a single upload sends per round trip; it is given back as the application reads
 *     the body. A client that sends past it gets {@code RST_STREAM(FLOW_CONTROL_ERROR)} on that stream, and the
 *     connection lives on. A stream whose handler does not read holds its window until the response ends or the stream
 *     is reset, against the connection window. From {@value #MIN_HTTP2_WINDOW} (the HTTP/2 default) to {@value
 *     #MAX_HTTP2_WINDOW} (RFC 9113 section 6.9.1), and at most {@code http2ConnectionWindow}: a stream cannot hold more
 *     than its connection, so a wider stream window is refused
 * @param maxOpenFiles most files the server holds open at once to send them (default: {@value
 *     #DEFAULT_MAX_OPEN_FILES}), counted from the moment a handler opens one for its response ({@link
 *     Request#openFiles()}, as {@code StaticFileHandler} does) to the end of its body. A request that finds no place
 *     free gets {@code 503}, and holds nothing while it waits for none. Each HTTP/2 connection also holds at most 16
 *     such files at once, whatever this limit. One descriptor is held per file, so keep the limit well below the file
 *     descriptor limit of the process, with {@code maxConnections} and the descriptors of the application.
 *     {@value #UNLIMITED_CONNECTIONS} for no limit; {@code 0} and anything below {@value #UNLIMITED_CONNECTIONS} are
 *     refused
 */
public record ServerConfig(
        String host,
        int port,
        int backlog,
        Duration readTimeout,
        Duration writeTimeout,
        Duration idleTimeout,
        long maxRequestSize,
        int maxHeaderSize,
        long maxDrainSize,
        SSLContext sslContext,
        ClientAuth clientAuth,
        List<String> alpnProtocols,
        Duration shutdownGracePeriod,
        boolean exposeBuildInfo,
        int maxConnections,
        Duration streamIdleTimeout,
        int maxConnectionsPerAddress,
        int http2ConnectionWindow,
        int http2StreamWindow,
        ConnectionShares connectionShares,
        int maxOpenFiles) {

    /** The default {@code maxOpenFiles}: 256 files, a fraction of the descriptors a process usually may open. */
    public static final int DEFAULT_MAX_OPEN_FILES = 256;

    /** The default {@code maxConnections}. */
    public static final int DEFAULT_MAX_CONNECTIONS = 10_000;

    /** The default {@code maxConnectionsPerAddress}: a tenth of the default {@code maxConnections}. */
    public static final int DEFAULT_MAX_CONNECTIONS_PER_ADDRESS = 1_000;

    /** The default {@code http2ConnectionWindow}: 1 MiB, the connection window of Jetty. */
    public static final int DEFAULT_HTTP2_CONNECTION_WINDOW = 1024 * 1024;

    /** The default {@code http2StreamWindow}: 512 KiB, the stream window of Jetty. */
    public static final int DEFAULT_HTTP2_STREAM_WINDOW = 512 * 1024;

    /** The least {@code http2ConnectionWindow} or {@code http2StreamWindow}: the HTTP/2 default window, 2^16-1. */
    public static final int MIN_HTTP2_WINDOW = 65_535;

    /** The most {@code http2ConnectionWindow} or {@code http2StreamWindow}: the largest HTTP/2 window, 2^31-1. */
    public static final int MAX_HTTP2_WINDOW = Integer.MAX_VALUE;

    /** The {@code maxConnections}, {@code maxConnectionsPerAddress} or {@code maxOpenFiles} that sets no limit. */
    public static final int UNLIMITED_CONNECTIONS = -1;

    /** The default {@code streamIdleTimeout}. */
    public static final Duration DEFAULT_STREAM_IDLE_TIMEOUT = Duration.ofMinutes(5);

    /**
     * Validates the components the server cannot run with.
     *
     * @throws NullPointerException when {@code clientAuth} is {@code null}
     * @throws IllegalArgumentException when {@code clientAuth} is not {@link ClientAuth#NONE} and
     *     {@code sslContext} is {@code null}, when {@code maxDrainSize} is negative, or when {@code maxConnections}
     *     or {@code maxConnectionsPerAddress} is {@code 0} or below {@value #UNLIMITED_CONNECTIONS}, when
     *     {@code http2ConnectionWindow} or {@code http2StreamWindow} is outside {@value #MIN_HTTP2_WINDOW} to
     *     {@value #MAX_HTTP2_WINDOW}, or when {@code http2StreamWindow} exceeds {@code http2ConnectionWindow}, or when
     *     {@code maxOpenFiles} is {@code 0} or below {@value #UNLIMITED_CONNECTIONS}
     */
    public ServerConfig {
        Objects.requireNonNull(clientAuth, "clientAuth");
        Objects.requireNonNull(connectionShares, "connectionShares");
        if (sslContext == null && clientAuth != ClientAuth.NONE) {
            throw new IllegalArgumentException("clientAuth " + clientAuth + " requires TLS: configure an SSLContext");
        }
        if (maxDrainSize < 0) throw new IllegalArgumentException("maxDrainSize must be >= 0, got " + maxDrainSize);
        checkConnectionLimit("maxConnections", maxConnections);
        checkConnectionLimit("maxConnectionsPerAddress", maxConnectionsPerAddress);
        checkConnectionLimit("maxOpenFiles", maxOpenFiles);
        checkHttp2Window("http2ConnectionWindow", http2ConnectionWindow);
        checkHttp2Window("http2StreamWindow", http2StreamWindow);
        if (http2StreamWindow > http2ConnectionWindow) {
            throw new IllegalArgumentException("http2StreamWindow (" + http2StreamWindow
                    + ") must not exceed http2ConnectionWindow (" + http2ConnectionWindow
                    + "): a stream cannot hold more than its connection, so the wider window would never be used");
        }
    }

    /** Checks an HTTP/2 receive window: at least the HTTP/2 default, at most 2^31-1 (RFC 9113 section 6.9.1). */
    private static void checkHttp2Window(String name, int window) {
        if (window < MIN_HTTP2_WINDOW) {
            throw new IllegalArgumentException(name + " must be between " + MIN_HTTP2_WINDOW + " and "
                    + MAX_HTTP2_WINDOW + " bytes (RFC 9113 section 6.9.1), got " + window);
        }
    }

    /** Checks a connection limit: positive, or {@value #UNLIMITED_CONNECTIONS} for no limit. */
    private static void checkConnectionLimit(String name, int limit) {
        if (limit == 0 || limit < UNLIMITED_CONNECTIONS) {
            throw new IllegalArgumentException(
                    name + " must be positive, or " + UNLIMITED_CONNECTIONS + " for no limit, got " + limit);
        }
    }

    /**
     * The configuration without {@code maxOpenFiles}, which gets its default ({@value #DEFAULT_MAX_OPEN_FILES}): the
     * canonical constructor of the releases before that component.
     */
    @SuppressWarnings("java:S107") // the canonical constructor of the previous release, kept for its callers
    public ServerConfig(
            String host,
            int port,
            int backlog,
            Duration readTimeout,
            Duration writeTimeout,
            Duration idleTimeout,
            long maxRequestSize,
            int maxHeaderSize,
            long maxDrainSize,
            SSLContext sslContext,
            ClientAuth clientAuth,
            List<String> alpnProtocols,
            Duration shutdownGracePeriod,
            boolean exposeBuildInfo,
            int maxConnections,
            Duration streamIdleTimeout,
            int maxConnectionsPerAddress,
            int http2ConnectionWindow,
            int http2StreamWindow,
            ConnectionShares connectionShares) {
        this(
                host,
                port,
                backlog,
                readTimeout,
                writeTimeout,
                idleTimeout,
                maxRequestSize,
                maxHeaderSize,
                maxDrainSize,
                sslContext,
                clientAuth,
                alpnProtocols,
                shutdownGracePeriod,
                exposeBuildInfo,
                maxConnections,
                streamIdleTimeout,
                maxConnectionsPerAddress,
                http2ConnectionWindow,
                http2StreamWindow,
                connectionShares,
                DEFAULT_MAX_OPEN_FILES);
    }

    /**
     * The configuration without {@code connectionShares}, which gets {@link ConnectionShares#DEFAULT}, nor {@code
     * maxOpenFiles}, which gets its default: the canonical constructor of the releases before those components.
     */
    @SuppressWarnings("java:S107") // the canonical constructor of the previous release, kept for its callers
    public ServerConfig(
            String host,
            int port,
            int backlog,
            Duration readTimeout,
            Duration writeTimeout,
            Duration idleTimeout,
            long maxRequestSize,
            int maxHeaderSize,
            long maxDrainSize,
            SSLContext sslContext,
            ClientAuth clientAuth,
            List<String> alpnProtocols,
            Duration shutdownGracePeriod,
            boolean exposeBuildInfo,
            int maxConnections,
            Duration streamIdleTimeout,
            int maxConnectionsPerAddress,
            int http2ConnectionWindow,
            int http2StreamWindow) {
        this(
                host,
                port,
                backlog,
                readTimeout,
                writeTimeout,
                idleTimeout,
                maxRequestSize,
                maxHeaderSize,
                maxDrainSize,
                sslContext,
                clientAuth,
                alpnProtocols,
                shutdownGracePeriod,
                exposeBuildInfo,
                maxConnections,
                streamIdleTimeout,
                maxConnectionsPerAddress,
                http2ConnectionWindow,
                http2StreamWindow,
                ConnectionShares.DEFAULT,
                DEFAULT_MAX_OPEN_FILES);
    }

    /**
     * The configuration without {@code http2ConnectionWindow} and {@code http2StreamWindow}, which get their defaults
     * ({@value #DEFAULT_HTTP2_CONNECTION_WINDOW} and {@value #DEFAULT_HTTP2_STREAM_WINDOW}): the canonical constructor
     * of the releases before those components.
     */
    @SuppressWarnings("java:S107") // the canonical constructor of the previous release, kept for its callers
    public ServerConfig(
            String host,
            int port,
            int backlog,
            Duration readTimeout,
            Duration writeTimeout,
            Duration idleTimeout,
            long maxRequestSize,
            int maxHeaderSize,
            long maxDrainSize,
            SSLContext sslContext,
            ClientAuth clientAuth,
            List<String> alpnProtocols,
            Duration shutdownGracePeriod,
            boolean exposeBuildInfo,
            int maxConnections,
            Duration streamIdleTimeout,
            int maxConnectionsPerAddress) {
        this(
                host,
                port,
                backlog,
                readTimeout,
                writeTimeout,
                idleTimeout,
                maxRequestSize,
                maxHeaderSize,
                maxDrainSize,
                sslContext,
                clientAuth,
                alpnProtocols,
                shutdownGracePeriod,
                exposeBuildInfo,
                maxConnections,
                streamIdleTimeout,
                maxConnectionsPerAddress,
                DEFAULT_HTTP2_CONNECTION_WINDOW,
                DEFAULT_HTTP2_STREAM_WINDOW);
    }

    /**
     * The configuration without {@code maxConnectionsPerAddress}, which gets its default ({@value
     * #DEFAULT_MAX_CONNECTIONS_PER_ADDRESS}): the canonical constructor of the releases before that component.
     */
    @SuppressWarnings("java:S107") // the canonical constructor of the previous release, kept for its callers
    public ServerConfig(
            String host,
            int port,
            int backlog,
            Duration readTimeout,
            Duration writeTimeout,
            Duration idleTimeout,
            long maxRequestSize,
            int maxHeaderSize,
            long maxDrainSize,
            SSLContext sslContext,
            ClientAuth clientAuth,
            List<String> alpnProtocols,
            Duration shutdownGracePeriod,
            boolean exposeBuildInfo,
            int maxConnections,
            Duration streamIdleTimeout) {
        this(
                host,
                port,
                backlog,
                readTimeout,
                writeTimeout,
                idleTimeout,
                maxRequestSize,
                maxHeaderSize,
                maxDrainSize,
                sslContext,
                clientAuth,
                alpnProtocols,
                shutdownGracePeriod,
                exposeBuildInfo,
                maxConnections,
                streamIdleTimeout,
                DEFAULT_MAX_CONNECTIONS_PER_ADDRESS);
    }

    /**
     * The configuration without {@code maxConnections} and {@code streamIdleTimeout}, which get their defaults
     * ({@value #DEFAULT_MAX_CONNECTIONS} and 5 minutes): the canonical constructor of the releases before those
     * components.
     */
    @SuppressWarnings("java:S107") // the canonical constructor of the previous release, kept for its callers
    public ServerConfig(
            String host,
            int port,
            int backlog,
            Duration readTimeout,
            Duration writeTimeout,
            Duration idleTimeout,
            long maxRequestSize,
            int maxHeaderSize,
            long maxDrainSize,
            SSLContext sslContext,
            ClientAuth clientAuth,
            List<String> alpnProtocols,
            Duration shutdownGracePeriod,
            boolean exposeBuildInfo) {
        this(
                host,
                port,
                backlog,
                readTimeout,
                writeTimeout,
                idleTimeout,
                maxRequestSize,
                maxHeaderSize,
                maxDrainSize,
                sslContext,
                clientAuth,
                alpnProtocols,
                shutdownGracePeriod,
                exposeBuildInfo,
                DEFAULT_MAX_CONNECTIONS,
                DEFAULT_STREAM_IDLE_TIMEOUT,
                DEFAULT_MAX_CONNECTIONS_PER_ADDRESS);
    }

    /**
     * The configuration without {@code exposeBuildInfo}, which it leaves off, nor {@code maxConnections} and {@code
     * streamIdleTimeout}, which get their defaults: the canonical constructor of the releases before those components.
     */
    public ServerConfig(
            String host,
            int port,
            int backlog,
            Duration readTimeout,
            Duration writeTimeout,
            Duration idleTimeout,
            long maxRequestSize,
            int maxHeaderSize,
            long maxDrainSize,
            SSLContext sslContext,
            ClientAuth clientAuth,
            List<String> alpnProtocols,
            Duration shutdownGracePeriod) {
        this(
                host,
                port,
                backlog,
                readTimeout,
                writeTimeout,
                idleTimeout,
                maxRequestSize,
                maxHeaderSize,
                maxDrainSize,
                sslContext,
                clientAuth,
                alpnProtocols,
                shutdownGracePeriod,
                false);
    }

    /** Default configuration (cleartext). */
    public static final ServerConfig DEFAULT = new ServerConfig(
            "0.0.0.0",
            8080,
            1024,
            Duration.ofSeconds(30),
            Duration.ofSeconds(30),
            Duration.ofSeconds(60),
            10L * 1024 * 1024,
            8192,
            1024L * 1024,
            null,
            ClientAuth.NONE,
            List.of("h2", "http/1.1"),
            Duration.ofSeconds(30),
            false,
            DEFAULT_MAX_CONNECTIONS,
            DEFAULT_STREAM_IDLE_TIMEOUT,
            DEFAULT_MAX_CONNECTIONS_PER_ADDRESS,
            DEFAULT_HTTP2_CONNECTION_WINDOW,
            DEFAULT_HTTP2_STREAM_WINDOW,
            ConnectionShares.DEFAULT,
            DEFAULT_MAX_OPEN_FILES);

    /** {@code true} if TLS is enabled. */
    public boolean tlsEnabled() {
        return sslContext != null;
    }
}
