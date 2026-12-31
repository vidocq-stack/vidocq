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

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The handlers of HTTP/2 streams run on the server's executor (BUG-20261209-113): while the server runs, each on a
 * thread of its own; before it starts and once it stops, a stream is rejected, which the connection answers with
 * RST_STREAM(REFUSED_STREAM). The socket-level test is {@code Http2ServerStopTest} in {@code chappe-tests}.
 */
@Timeout(30)
class ChappeServerStreamExecutorTest {

    private static ChappeServer server() {
        return (ChappeServer) new ChappeServerBuilder()
                .host("127.0.0.1")
                .port(0)
                .handler(_ -> Response.ok())
                .build();
    }

    @Test
    void aStreamIsRejectedBeforeTheServerStarts() {
        var server = server();
        assertThrows(RejectedExecutionException.class, () -> server.executeStream(() -> {}));
    }

    @Test
    void aStreamRunsOnAThreadOfItsOwnWhileTheServerRunsAndIsRejectedOnceItStops() throws InterruptedException {
        var server = server();
        server.start();
        var ran = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        try {
            server.executeStream(() -> {
                thread.set(Thread.currentThread());
                ran.countDown();
            });
            assertTrue(ran.await(10, TimeUnit.SECONDS), "the stream task runs");
            assertNotEquals(Thread.currentThread(), thread.get());
            assertTrue(thread.get().isVirtual(), "on a virtual thread");
        } finally {
            server.stop();
        }
        assertThrows(RejectedExecutionException.class, () -> server.executeStream(() -> {}));
    }
}
