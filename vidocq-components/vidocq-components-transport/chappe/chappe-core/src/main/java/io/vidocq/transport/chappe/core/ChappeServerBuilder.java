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
package io.vidocq.transport.chappe.core;

import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

import javax.net.ssl.SSLContext;

import io.vidocq.transport.chappe.api.ClientAuth;
import io.vidocq.transport.chappe.api.ConnectionShares;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.api.ServerConfig;

/**
 * Implementation of {@link Server.Builder} — accumulates configuration
 * and produces a {@link ChappeServer}.
 */
final class ChappeServerBuilder implements Server.Builder {

    private String host = ServerConfig.DEFAULT.host();
    private int port = ServerConfig.DEFAULT.port();
    private int backlog = ServerConfig.DEFAULT.backlog();
    private Duration readTimeout = ServerConfig.DEFAULT.readTimeout();
    private Duration writeTimeout = ServerConfig.DEFAULT.writeTimeout();
    private Duration idleTimeout = ServerConfig.DEFAULT.idleTimeout();
    private long maxRequestSize = ServerConfig.DEFAULT.maxRequestSize();
    private int maxHeaderSize = ServerConfig.DEFAULT.maxHeaderSize();
    private long maxDrainSize = ServerConfig.DEFAULT.maxDrainSize();
    private SSLContext sslContext;
    private ClientAuth clientAuth = ServerConfig.DEFAULT.clientAuth();
    private List<String> alpnProtocols = ServerConfig.DEFAULT.alpnProtocols();
    private Duration shutdownGracePeriod = ServerConfig.DEFAULT.shutdownGracePeriod();
    private boolean exposeBuildInfo = ServerConfig.DEFAULT.exposeBuildInfo();
    private int maxConnections = ServerConfig.DEFAULT.maxConnections();
    private int maxConnectionsPerAddress = ServerConfig.DEFAULT.maxConnectionsPerAddress();
    private ConnectionShares connectionShares = ServerConfig.DEFAULT.connectionShares();
    private Predicate<InetAddress> exemptFromAddressLimit = ConnectionSlots.NO_EXEMPTION;
    private int http2ConnectionWindow = ServerConfig.DEFAULT.http2ConnectionWindow();
    private int http2StreamWindow = ServerConfig.DEFAULT.http2StreamWindow();
    private int maxOpenFiles = ServerConfig.DEFAULT.maxOpenFiles();
    private Duration streamIdleTimeout = ServerConfig.DEFAULT.streamIdleTimeout();
    private boolean http2Cleartext = true;
    private Handler handler;

    @Override
    public Server.Builder port(int port) {
        this.port = port;
        return this;
    }

    @Override
    public Server.Builder host(String host) {
        this.host = host;
        return this;
    }

    @Override
    public Server.Builder handler(Handler handler) {
        this.handler = handler;
        return this;
    }

    @Override
    public Server.Builder backlog(int backlog) {
        this.backlog = backlog;
        return this;
    }

    @Override
    public Server.Builder readTimeout(Duration timeout) {
        this.readTimeout = timeout;
        return this;
    }

    @Override
    public Server.Builder writeTimeout(Duration timeout) {
        this.writeTimeout = timeout;
        return this;
    }

    @Override
    public Server.Builder idleTimeout(Duration timeout) {
        this.idleTimeout = timeout;
        return this;
    }

    @Override
    public Server.Builder maxRequestSize(long bytes) {
        this.maxRequestSize = bytes;
        return this;
    }

    @Override
    public Server.Builder maxHeaderSize(int bytes) {
        this.maxHeaderSize = bytes;
        return this;
    }

    @Override
    public Server.Builder maxDrainSize(long bytes) {
        if (bytes < 0) throw new IllegalArgumentException("maxDrainSize must be >= 0, got " + bytes);
        this.maxDrainSize = bytes;
        return this;
    }

    @Override
    public Server.Builder tls(SSLContext sslContext, ClientAuth clientAuth) {
        this.sslContext = sslContext;
        this.clientAuth = Objects.requireNonNull(clientAuth, "clientAuth");
        return this;
    }

    @Override
    public Server.Builder alpnProtocols(String... protocols) {
        this.alpnProtocols = List.of(protocols);
        return this;
    }

    @Override
    public Server.Builder shutdownGracePeriod(Duration duration) {
        this.shutdownGracePeriod = duration;
        return this;
    }

    @Override
    public Server.Builder exposeBuildInfo(boolean expose) {
        this.exposeBuildInfo = expose;
        return this;
    }

    @Override
    public Server.Builder maxConnections(int max) {
        this.maxConnections = connectionLimit("maxConnections", max);
        return this;
    }

    @Override
    public Server.Builder maxConnectionsPerAddress(int max) {
        this.maxConnectionsPerAddress = connectionLimit("maxConnectionsPerAddress", max);
        return this;
    }

    @Override
    public Server.Builder connectionShares(ConnectionShares shares) {
        this.connectionShares = Objects.requireNonNull(shares, "shares");
        return this;
    }

    @Override
    public Server.Builder maxOpenFiles(int max) {
        this.maxOpenFiles = connectionLimit("maxOpenFiles", max);
        return this;
    }

    @Override
    public Server.Builder http2ConnectionWindow(int bytes) {
        this.http2ConnectionWindow = http2Window("http2ConnectionWindow", bytes);
        return this;
    }

    @Override
    public Server.Builder http2StreamWindow(int bytes) {
        this.http2StreamWindow = http2Window("http2StreamWindow", bytes);
        return this;
    }

    /** An HTTP/2 receive window: from the HTTP/2 default to 2^31-1 (RFC 9113 section 6.9.1). */
    private static int http2Window(String name, int bytes) {
        if (bytes < ServerConfig.MIN_HTTP2_WINDOW) {
            throw new IllegalArgumentException(name + " must be between " + ServerConfig.MIN_HTTP2_WINDOW + " and "
                    + ServerConfig.MAX_HTTP2_WINDOW + " bytes (RFC 9113 section 6.9.1), got " + bytes);
        }
        return bytes;
    }

    @Override
    public Server.Builder exemptFromAddressLimit(Predicate<InetAddress> addresses) {
        this.exemptFromAddressLimit = Objects.requireNonNull(addresses, "addresses");
        return this;
    }

    /** A connection limit: positive, or {@link ServerConfig#UNLIMITED_CONNECTIONS} for no limit. */
    private static int connectionLimit(String name, int max) {
        if (max == 0 || max < ServerConfig.UNLIMITED_CONNECTIONS) {
            throw new IllegalArgumentException(
                    name + " must be positive, or " + ServerConfig.UNLIMITED_CONNECTIONS + " for no limit, got " + max);
        }
        return max;
    }

    @Override
    public Server.Builder streamIdleTimeout(Duration timeout) {
        this.streamIdleTimeout = timeout;
        return this;
    }

    @Override
    public Server.Builder http2Cleartext(boolean enabled) {
        this.http2Cleartext = enabled;
        return this;
    }

    @Override
    public Server build() {
        if (handler == null) {
            throw new IllegalStateException("Handler is required — call handler(Handler) before build()");
        }
        var config = new ServerConfig(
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
                maxOpenFiles);
        return new ChappeServer(config, handler, exemptFromAddressLimit, http2Cleartext);
    }
}
