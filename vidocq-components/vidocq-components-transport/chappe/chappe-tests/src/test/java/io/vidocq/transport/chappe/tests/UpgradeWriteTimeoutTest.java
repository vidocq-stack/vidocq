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
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import io.vidocq.transport.chappe.api.ConnectionUpgrade;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.api.UpgradeHandler;
import io.vidocq.transport.chappe.api.UpgradedConnection;
import io.vidocq.transport.chappe.tests.ChaosServer.Transport;
import io.vidocq.transport.chappe.testsupport.RawClient;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * {@code writeTimeout} bounds each write of an upgraded connection ({@link ConnectionUpgrade}), as it bounds the other
 * writes of the server. It bounds nothing but writes: a connection that says nothing stays.
 */
class UpgradeWriteTimeoutTest {

    private static final String UPGRADE =
            "GET /u HTTP/1.1\r\nHost: localhost\r\nUpgrade: flood\r\nConnection: Upgrade\r\n\r\n";

    private final List<RawClient> stalled = new ArrayList<>();

    @ParameterizedTest
    @EnumSource(names = {"H1", "H1_TLS"})
    void aBlockedWriteFailsAtTheWriteTimeout(Transport transport) throws Exception {
        var failed = new CountDownLatch(SLOTS);
        try (var server = start(transport, Duration.ofSeconds(1), connection -> flood(connection, failed))) {
            stallEverySlot(server);
            ChaosServer.await(failed, "writes that failed");
            server.assertSlotsFree();
        } finally {
            closeStalled();
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"H1", "H1_TLS"})
    void aTimedOutWriteEndsTheConnectionOfAnApplicationThatDoesNotCloseIt(Transport transport) throws Exception {
        var failed = new CountDownLatch(SLOTS);
        // onUpgrade returns at once, and the writer's own thread never calls close().
        UpgradeHandler handler = connection -> Thread.ofVirtual().start(() -> {
            try {
                flood(connection, failed);
            } catch (IOException _) {
                // expected: the write timed out
            }
        });
        try (var server = start(transport, Duration.ofSeconds(1), handler)) {
            stallEverySlot(server);
            ChaosServer.await(failed, "writes that failed");
            server.assertSlotsFree();
        } finally {
            closeStalled();
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"H1", "H1_TLS"})
    void aSilenceLongerThanTheWriteTimeoutKeepsTheUpgradedConnection(Transport transport) throws Exception {
        var writeTimeout = Duration.ofMillis(500);
        UpgradeHandler handler = connection -> {
            connection.output().write("before,".getBytes(StandardCharsets.US_ASCII));
            Thread.sleep(writeTimeout.multipliedBy(3)); // NOSONAR java:S2925 - the silence is the scenario
            connection.output().write("after".getBytes(StandardCharsets.US_ASCII));
            connection.close();
        };
        try (var server = start(transport, writeTimeout, handler);
                var client = server.connect()) {
            client.send(UPGRADE);
            assertTrue(client.readHead().startsWith("HTTP/1.1 101 "));
            assertEquals("before,after", client.readToEnd());
        }
    }

    private static ChaosServer start(Transport transport, Duration writeTimeout, UpgradeHandler handler) {
        var headers = Headers.builder()
                .add("Upgrade", "flood")
                .add("Connection", "Upgrade")
                .build();
        return ChaosServer.start(
                transport,
                _ -> new ConnectionUpgrade(StatusCode.SWITCHING_PROTOCOLS, headers, handler),
                b -> b.writeTimeout(writeTimeout));
    }

    /** Writes until a write fails, then counts down and throws what failed it. */
    private static void flood(UpgradedConnection connection, CountDownLatch failed) throws IOException {
        var chunk = new byte[64 * 1024];
        try {
            while (true) connection.output().write(chunk);
        } finally {
            failed.countDown();
        }
    }

    /** Takes every slot with a client that reads the {@code 101} and nothing after it. */
    private void stallEverySlot(ChaosServer server) throws IOException {
        for (int i = 0; i < SLOTS; i++) {
            var client = server.connect(4096);
            stalled.add(client);
            client.send(UPGRADE);
            assertTrue(client.readHead().startsWith("HTTP/1.1 101 "));
        }
    }

    private void closeStalled() throws IOException {
        for (var client : stalled) client.close();
    }
}
