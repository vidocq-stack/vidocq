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
package io.vidocq.jakartaee.cassini.jdkhttp;

import com.sun.net.httpserver.HttpServer;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The JDK transport sets no request-read deadline, no response-write deadline and no cap on connections. A server that
 * listens on more than the loopback says so when it starts, and names the transport and the settings that bound it.
 */
class JdkHttpWideListenWarningTest {

    @Path("ping")
    public static class Ping {
        @GET
        public String ping() {
            return "pong";
        }
    }

    private static final Application APPLICATION = new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Ping.class);
        }
    };

    private static JdkHttpAdapter adapter() {
        return new JdkHttpAdapter(CassiniStack.builder().application(APPLICATION).build().adapter());
    }

    private static java.util.List<LogRecord> warningsWhileServing(InetSocketAddress address) throws IOException {
        try (LogCapture log = LogCapture.of(JdkHttpAdapter.class.getName())) {
            HttpServer server = adapter().serve(address);
            server.stop(0);
            return log.at(Level.WARNING);
        }
    }

    @Test
    void aServerOnEveryAddressWarns() throws Exception {
        var warnings = warningsWhileServing(new InetSocketAddress(0));
        assertEquals(1, warnings.size(), "one warning when the server listens on every address");
        String message = warnings.get(0).getMessage();
        assertTrue(message.contains("cassini-chappe"), message);
        assertTrue(message.contains("sun.net.httpserver."), message);
        assertTrue(message.contains("deadline"), message);
        assertTrue(message.contains("connection"), message);
    }

    @Test
    void aServerOnTheLoopbackDoesNotWarn() throws Exception {
        assertTrue(warningsWhileServing(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).isEmpty());
    }

    @Test
    void aServerOnAnotherAddressThanTheLoopbackWarns() throws Exception {
        var candidates = java.net.NetworkInterface.networkInterfaces()
                .flatMap(java.net.NetworkInterface::inetAddresses)
                .filter(a -> !a.isLoopbackAddress() && !a.isLinkLocalAddress() && a instanceof java.net.Inet4Address)
                .toList();
        org.junit.jupiter.api.Assumptions.assumeFalse(candidates.isEmpty(), "no non-loopback address on this host");
        assertEquals(1, warningsWhileServing(new InetSocketAddress(candidates.get(0), 0)).size());
    }
}
