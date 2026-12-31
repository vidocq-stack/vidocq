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

import static io.vidocq.transport.chappe.tests.ChaosServer.SLOTS;
import static io.vidocq.transport.chappe.tests.H2TestConnection.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.tests.ChaosServer.Transport;
import io.vidocq.transport.chappe.testsupport.RawClient;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A client that resets its connection, in the middle of a request or of a response: the handler returns, the response
 * body is closed and the slot comes back. Every timeout is far longer than the test waits, so only the reset can end
 * these connections.
 */
class SlotsAfterResetTest {

    private static final Duration NEVER = Duration.ofMinutes(10);

    @ParameterizedTest
    @EnumSource
    void theSlotsComeBackAfterResetsInARequestHead(Transport transport) throws Exception {
        try (var server = ChaosServer.start(transport, _ -> Response.ok("pong"), SlotsAfterResetTest::noTimeouts)) {
            var clients = new ArrayList<RawClient>();
            var streams = new ArrayList<H2TestConnection>();
            // A first exchange on each: the server holds all its slots before the resets.
            for (int i = 0; i < SLOTS; i++) {
                var client = server.connect();
                clients.add(client);
                if (transport.h2()) {
                    var h2 = ChaosServer.h2(client);
                    streams.add(h2);
                    h2.headers(1, true, requestHeaders("GET", "/"));
                    h2.flush();
                    assertEquals("200", h2.reply(1).status());
                } else {
                    client.send("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    assertTrue(client.readHead().startsWith("HTTP/1.1 200 "));
                }
            }
            for (int i = 0; i < SLOTS; i++) {
                if (transport.h2()) {
                    streams.get(i).frame(TYPE_HEADERS, FLAG_END_STREAM, 3, requestHeaders("GET", "/"));
                    streams.get(i).flush();
                } else {
                    clients.get(i).send("GET / HTTP/1.1\r\nHost: loc");
                }
                clients.get(i).reset();
            }
            server.assertSlotsFree();
        }
    }

    @ParameterizedTest
    @EnumSource
    void aResetInARequestBodyFailsTheReadAndTheSlotComesBack(Transport transport) throws Exception {
        var reading = new CountDownLatch(SLOTS);
        var returned = new CountDownLatch(SLOTS);
        var failed = new AtomicInteger();
        try (var server = ChaosServer.start(
                transport,
                request -> {
                    try {
                        var body = request.body().asInputStream();
                        body.readNBytes(10);
                        reading.countDown();
                        body.readAllBytes();
                        return Response.ok("whole");
                    } catch (IOException e) {
                        failed.incrementAndGet();
                        throw e;
                    } finally {
                        returned.countDown();
                    }
                },
                SlotsAfterResetTest::noTimeouts)) {
            var clients = new ArrayList<RawClient>();
            for (int i = 0; i < SLOTS; i++) {
                var client = server.connect();
                clients.add(client);
                if (transport.h2()) {
                    var h2 = ChaosServer.h2(client);
                    h2.headers(1, false, requestHeaders("POST", "/upload"));
                    h2.data(1, false, new byte[10]);
                    h2.flush();
                } else {
                    client.send("POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: 1000\r\n\r\n0123456789");
                }
            }
            ChaosServer.await(reading, "handlers reading their body");
            for (var client : clients) client.reset();
            ChaosServer.await(returned, "handlers back from their body read");
            assertEquals(SLOTS, failed.get(), "a body cut by a reset must fail the read, not end it");
            server.assertSlotsFree();
        }
    }

    @ParameterizedTest
    @EnumSource
    void aResetInAResponseClosesItsBodyAndTheSlotComesBack(Transport transport) throws Exception {
        var closed = new CountDownLatch(SLOTS);
        try (var server = ChaosServer.start(
                transport,
                _ -> Response.builder()
                        .body(Body.of(new ChaosServer.EndlessBody(closed), -1))
                        .build(),
                SlotsAfterResetTest::noTimeouts)) {
            List<RawClient> clients = new ArrayList<>();
            for (int i = 0; i < SLOTS; i++) {
                var client = server.connect();
                clients.add(client);
                if (transport.h2()) {
                    var h2 = ChaosServer.h2WithOpenWindows(client);
                    h2.headers(1, true, requestHeaders("GET", "/stream"));
                    h2.flush();
                    h2.await(TYPE_DATA, 1);
                } else {
                    client.send("GET /stream HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    assertTrue(client.readHead().startsWith("HTTP/1.1 200 "));
                    assertEquals(1024, client.socket().getInputStream().readNBytes(1024).length);
                }
            }
            for (var client : clients) client.reset();
            ChaosServer.await(closed, "response bodies closed");
            server.assertSlotsFree();
        }
    }

    private static Server.Builder noTimeouts(Server.Builder builder) {
        return builder.readTimeout(NEVER).writeTimeout(NEVER).idleTimeout(NEVER);
    }
}
