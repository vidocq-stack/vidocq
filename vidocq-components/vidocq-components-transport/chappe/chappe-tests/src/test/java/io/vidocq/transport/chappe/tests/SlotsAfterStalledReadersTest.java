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
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.tests.ChaosServer.Transport;
import io.vidocq.transport.chappe.testsupport.RawClient;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A client that reads the head of its response and nothing more: a write then waits for it, the write timeout ends the
 * connection and the slot comes back. The stalled clients stay open throughout.
 */
class SlotsAfterStalledReadersTest {

    /** Far more than the socket buffers of both sides hold: the server cannot write it all. */
    private static final int LARGE = 32 * 1024 * 1024;

    private final List<RawClient> stalled = new ArrayList<>();

    @ParameterizedTest
    @EnumSource
    void aStreamedResponseNobodyReadsIsClosedAndTheSlotComesBack(Transport transport) throws Exception {
        var closed = new CountDownLatch(SLOTS);
        try (var server = ChaosServer.start(
                transport,
                _ -> Response.builder()
                        .body(Body.of(new ChaosServer.EndlessBody(closed), -1))
                        .build(),
                SlotsAfterStalledReadersTest::shortWrites)) {
            readHeadsOnly(server, transport);
            ChaosServer.await(closed, "response bodies closed");
            server.assertSlotsFree();
        } finally {
            closeStalled();
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"H1_TLS", "H2_TLS"})
    void theSlotsComeBackWhenNobodyReadsAFixedResponseOverTls(Transport transport) throws Exception {
        var bytes = new byte[LARGE];
        try (var server = ChaosServer.start(
                transport,
                _ -> Response.builder().body(Body.of(bytes)).build(),
                SlotsAfterStalledReadersTest::shortWrites)) {
            readHeadsOnly(server, transport);
            server.assertSlotsFree();
        } finally {
            closeStalled();
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"H1_TLS", "H2_TLS"})
    void theSlotsComeBackWhenNobodyReadsAFileResponseOverTls(Transport transport, @TempDir Path dir) throws Exception {
        Path file = dir.resolve("large.bin");
        try (var random = new RandomAccessFile(file.toFile(), "rw")) {
            random.setLength(LARGE);
        }
        try (var server = ChaosServer.start(
                transport,
                _ -> Response.builder().body(Body.ofFile(file)).build(),
                SlotsAfterStalledReadersTest::shortWrites)) {
            readHeadsOnly(server, transport);
            server.assertSlotsFree();
        } finally {
            closeStalled();
        }
    }

    /** Takes every slot with a client that reads up to the head of its response, the proof that it holds one. */
    private void readHeadsOnly(ChaosServer server, Transport transport) throws IOException {
        for (int i = 0; i < SLOTS; i++) {
            var client = server.connect(4096);
            stalled.add(client);
            if (transport.h2()) {
                var h2 = ChaosServer.h2WithOpenWindows(client);
                h2.headers(1, true, requestHeaders("GET", "/large"));
                h2.flush();
                assertEquals("200", h2.await(TYPE_HEADERS, 1).headers().get(":status"));
            } else {
                client.send("GET /large HTTP/1.1\r\nHost: localhost\r\n\r\n");
                assertTrue(client.readHead().startsWith("HTTP/1.1 200 "));
            }
        }
    }

    private static Server.Builder shortWrites(Server.Builder builder) {
        return builder.writeTimeout(Duration.ofSeconds(1));
    }

    private void closeStalled() throws IOException {
        for (var client : stalled) client.close();
    }
}
