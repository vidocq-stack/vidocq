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

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.tests.ChaosServer.Transport;
import io.vidocq.transport.chappe.testsupport.RawClient;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A request that stalls, in its head or in its body, ends at the server's timeouts, and its connection gives its slot
 * back: with every slot held by such a request, as many new connections are served afterwards. The hostile clients
 * stay open: only the server ends them.
 */
class SlotsAfterStalledRequestsTest {

    private final List<RawClient> stalled = new ArrayList<>();

    @ParameterizedTest
    @EnumSource
    void theSlotsComeBackAfterStalledRequestHeads(Transport transport) throws Exception {
        try (var server = ChaosServer.start(transport, _ -> Response.ok("unused"), b -> bounds(transport, b))) {
            for (int i = 0; i < SLOTS; i++) {
                var client = connect(server);
                if (transport.h2()) {
                    var h2 = ChaosServer.h2(client);
                    // A header block that never ends: no END_HEADERS, and no CONTINUATION follows.
                    h2.frame(TYPE_HEADERS, FLAG_END_STREAM, 1, requestHeaders("GET", "/"));
                    h2.flush();
                } else {
                    client.send("GET / HTTP/1.1\r\nHost: loc");
                }
            }
            for (var client : stalled) client.readToEnd();
            server.assertSlotsFree();
        } finally {
            closeStalled();
        }
    }

    @ParameterizedTest
    @EnumSource
    void theSlotsComeBackAfterStalledRequestBodies(Transport transport) throws Exception {
        var returned = new CountDownLatch(SLOTS);
        try (var server = ChaosServer.start(
                transport,
                request -> {
                    try {
                        request.body().asInputStream().readAllBytes();
                        return Response.ok("whole");
                    } finally {
                        returned.countDown();
                    }
                },
                b -> bounds(transport, b))) {
            for (int i = 0; i < SLOTS; i++) {
                var client = connect(server);
                if (transport.h2()) {
                    var h2 = ChaosServer.h2(client);
                    h2.headers(1, false, requestHeaders("POST", "/upload"));
                    h2.data(1, false, new byte[10]);
                    h2.flush();
                } else {
                    client.send("POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: 1000\r\n\r\n0123456789");
                }
            }
            ChaosServer.await(returned, "handlers back from their body read");
            for (var client : stalled) client.readToEnd();
            server.assertSlotsFree();
        } finally {
            closeStalled();
        }
    }

    /**
     * A short read timeout. Over HTTP/2 the connection of a failed stream stays until it is idle, so the idle timeout is
     * short too, but long enough for a handshake on a loaded machine.
     */
    private static Server.Builder bounds(Transport transport, Server.Builder builder) {
        return builder.readTimeout(Duration.ofSeconds(1)).idleTimeout(Duration.ofSeconds(transport.h2() ? 5 : 60));
    }

    private RawClient connect(ChaosServer server) throws IOException {
        var client = server.connect();
        stalled.add(client);
        return client;
    }

    private void closeStalled() throws IOException {
        for (var client : stalled) client.close();
    }
}
