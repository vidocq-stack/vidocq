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

import static io.vidocq.transport.chappe.tests.H2TestConnection.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code Server.stop()} interrupts the handlers of HTTP/2 streams and waits for them up to
 * {@code shutdownGracePeriod}, as it does for HTTP/1.1 (BUG-20261209-113). Before the fix each stream ran on a
 * virtual thread of its own, outside the server's executor: {@code stop()} returned with the handler still
 * blocked, and nothing ever interrupted it.
 */
@Timeout(60)
class Http2ServerStopTest {

    private Server server;

    /** What the handler waits for when it is not interrupted: released by {@link #tearDown()}. */
    private final CountDownLatch hold = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        hold.countDown();
        if (server != null) server.stop();
    }

    @Test
    void stopInterruptsTheHandlerOfAnHttp2StreamAndWaitsForIt() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var ended = new CountDownLatch(1);
        server = Server.builder()
                .port(0)
                // stop() first lets the stream complete after its GOAWAY, within the grace period
                // (BUG-20261211-65), then interrupts it: a short one keeps the test short.
                .shutdownGracePeriod(Duration.ofSeconds(1))
                .handler(_ -> {
                    entered.countDown();
                    try {
                        hold.await();
                    } catch (InterruptedException _) {
                        interrupted.set(true);
                        Thread.currentThread().interrupt();
                    } finally {
                        ended.countDown();
                    }
                    return Response.ok();
                })
                .build();
        server.start();

        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();
            assertTrue(entered.await(30, TimeUnit.SECONDS), "the handler must start");

            server.stop();

            assertTrue(interrupted.get(), "stop() must interrupt the handler of the stream");
            assertEquals(0, ended.getCount(), "stop() must wait for the handler of the stream");
        }
    }
}
