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
package io.vidocq.chappe.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import java.time.Duration;
import java.util.function.Predicate;

import javax.net.ssl.SSLContext;

import org.junit.jupiter.api.Test;

/**
 * The limit per client address a {@link Server.Builder} of another provider, written before it, gets: none, and it
 * says so (BUG-20261216-21).
 */
class ServerBuilderDefaultsTest {

    private final Server.Builder older = new OlderBuilder();

    @Test
    void anOlderBuilderRefusesALimitPerAddress() {
        var e = assertThrows(UnsupportedOperationException.class, () -> older.maxConnectionsPerAddress(10));

        assertEquals("maxConnectionsPerAddress is not supported by " + OlderBuilder.class.getName(), e.getMessage());
    }

    @Test
    void anOlderBuilderRefusesTheHttp2Windows() {
        var connection = assertThrows(UnsupportedOperationException.class, () -> older.http2ConnectionWindow(1 << 20));
        var stream = assertThrows(UnsupportedOperationException.class, () -> older.http2StreamWindow(1 << 19));

        assertEquals(
                "http2ConnectionWindow is not supported by " + OlderBuilder.class.getName(), connection.getMessage());
        assertEquals("http2StreamWindow is not supported by " + OlderBuilder.class.getName(), stream.getMessage());
    }

    @Test
    void anOlderBuilderRefusesExemptions() {
        Predicate<InetAddress> proxies = InetAddress::isLoopbackAddress;

        var e = assertThrows(UnsupportedOperationException.class, () -> older.exemptFromAddressLimit(proxies));

        assertEquals("exemptFromAddressLimit is not supported by " + OlderBuilder.class.getName(), e.getMessage());
    }

    @Test
    void anOlderBuilderRefusesToTurnHttp2OverPlainHttpOff() {
        var e = assertThrows(UnsupportedOperationException.class, () -> older.http2Cleartext(false));

        assertEquals("http2Cleartext is not supported by " + OlderBuilder.class.getName(), e.getMessage());
    }

    /** A {@link Server.Builder} that implements only the abstract methods. */
    private static final class OlderBuilder implements Server.Builder {
        @Override
        public Server.Builder port(int port) {
            return this;
        }

        @Override
        public Server.Builder host(String host) {
            return this;
        }

        @Override
        public Server.Builder handler(Handler handler) {
            return this;
        }

        @Override
        public Server.Builder backlog(int backlog) {
            return this;
        }

        @Override
        public Server.Builder readTimeout(Duration timeout) {
            return this;
        }

        @Override
        public Server.Builder writeTimeout(Duration timeout) {
            return this;
        }

        @Override
        public Server.Builder idleTimeout(Duration timeout) {
            return this;
        }

        @Override
        public Server.Builder maxRequestSize(long bytes) {
            return this;
        }

        @Override
        public Server.Builder maxHeaderSize(int bytes) {
            return this;
        }

        @Override
        public Server.Builder maxDrainSize(long bytes) {
            return this;
        }

        @Override
        public Server.Builder tls(SSLContext sslContext, ClientAuth clientAuth) {
            return this;
        }

        @Override
        public Server.Builder alpnProtocols(String... protocols) {
            return this;
        }

        @Override
        public Server.Builder shutdownGracePeriod(Duration duration) {
            return this;
        }

        @Override
        public Server.Builder exposeBuildInfo(boolean expose) {
            return this;
        }

        @Override
        public Server build() {
            throw new UnsupportedOperationException();
        }
    }
}
