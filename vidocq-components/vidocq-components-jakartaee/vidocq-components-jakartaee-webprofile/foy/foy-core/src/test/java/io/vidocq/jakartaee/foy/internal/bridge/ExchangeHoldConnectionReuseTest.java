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
package io.vidocq.jakartaee.foy.internal.bridge;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ExchangeHold} lets the release of a body that ended early return at once when chappe closes the
 * connection after the response: no next request can then reach the running servlet. Its reading of the
 * request must match chappe's decision exactly, or a connection chappe reuses would read a next request
 * under the servlet (BUG-20261205-87). This test pins the two together, on the wire.
 */
@Timeout(60)
class ExchangeHoldConnectionReuseTest {

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    /**
     * {@code Connection} is a list of tokens, on one line or several ({@code |} separates the lines here): chappe and
     * the hold both read {@code close} and {@code keep-alive} anywhere in it. Both compared the first line as a whole,
     * so {@code close, TE} kept the connection (BUG-20261209-122).
     */
    @ParameterizedTest(name = "{0} Connection: {1}")
    @CsvSource({
            "HTTP/1.1, none, true",
            "HTTP/1.1, close, false",
            "HTTP/1.1, Close, false",
            "HTTP/1.1, keep-alive, true",
            "HTTP/1.1, 'close, TE', false",
            "HTTP/1.1, 'TE, close', false",
            "HTTP/1.1, TE|close, false",
            "HTTP/1.1, upgrade, true",
            "HTTP/1.0, none, false",
            "HTTP/1.0, keep-alive, true",
            "HTTP/1.0, Keep-Alive, true",
            "HTTP/1.0, 'keep-alive, TE', true",
            "HTTP/1.0, TE|keep-alive, true",
            "HTTP/1.0, 'keep-alive, close', false",
            "HTTP/1.0, close, false"
    })
    void theHoldReadsTheReuseOfTheConnectionAsChappeDecidesIt(String version, String connection, boolean reused)
            throws Exception {
        var decided = new CompletableFuture<Boolean>();
        var served = new AtomicInteger();
        server = Server.builder().host("127.0.0.1").port(0).handler(req -> {
            if (served.getAndIncrement() == 0) decided.complete(ExchangeHold.connectionReused(req));
            return Response.ok("ok");
        }).build();
        server.start();

        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(20_000);
            var header = new StringBuilder();
            if (!"none".equals(connection)) {
                for (String line : connection.split("\\|", -1)) {
                    header.append("Connection: ").append(line).append("\r\n");
                }
            }
            socket.getOutputStream().write(("GET /first " + version + "\r\nHost: x\r\n" + header + "\r\n"
                    + "GET /second HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            socket.getInputStream().readAllBytes(); // chappe closes after the first or the second response
        }
        assertEquals(reused ? 2 : 1, served.get(), "the requests chappe served on the connection");
        assertEquals(reused, decided.get(10, TimeUnit.SECONDS), "the hold's reading of the connection");
    }
}
