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
package io.vidocq.transport.chappe.grpc.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.http.h2.Http2Settings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A server that completes the HTTP/2 preface, opens its windows wide, then never reads again: the client's writes
 * fill the socket buffers and block. They must not block for ever, nor hold {@link GrpcClient#close()}.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class GrpcClientStalledServerTest {

    /** Far more than the socket buffers of both sides hold, so the writes block. */
    private static final byte[] LARGE = new byte[32 * 1024 * 1024];

    /** What the server reads of the request before it stops reading: proof that the client is sending. */
    private static final int READ_BEFORE_STALL = 1024 * 1024;

    /** Windows as wide as HTTP/2 allows: flow control never stops the client, only the unread socket does. */
    private static final Http2Settings WIDE_OPEN =
            new Http2Settings(4_096, false, 100, Integer.MAX_VALUE, 16_384, 65_536);

    private static FakeH2Server stalledServer(CountDownLatch stalled) throws Exception {
        return new FakeH2Server(
                conn -> {
                    conn.writer.writeWindowUpdate(0, Integer.MAX_VALUE - 65_535);
                    // The client is sending: once this much has arrived, the rest of the 32 MiB cannot fit in the
                    // socket buffers, and its send blocks.
                    conn.socket.getInputStream().readNBytes(READ_BEFORE_STALL);
                    stalled.countDown();
                    // Never reads again; the socket stays open until the test closes the server.
                    new CountDownLatch(1).await();
                },
                WIDE_OPEN);
    }

    @Test
    void a_write_the_server_never_reads_ends_the_call_and_the_connection_at_the_write_timeout() throws Exception {
        var stalled = new CountDownLatch(1);
        try (var server = stalledServer(stalled);
                var client = GrpcClient.builder(server.uri())
                        .deadline(Duration.ofSeconds(30))
                        .writeTimeout(Duration.ofMillis(500))
                        .build()) {
            long start = System.nanoTime();
            GrpcResponse response = client.unary("s.S", "M", LARGE);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertEquals(GrpcStatus.UNAVAILABLE, response.status(), response.toString());
            assertTrue(elapsedMillis < 15_000, "the call waited " + elapsedMillis + " ms, not the write timeout");
        }
    }

    @Test
    void close_does_not_wait_for_a_write_the_server_never_reads() throws Exception {
        var stalled = new CountDownLatch(1);
        try (var server = stalledServer(stalled)) {
            // No deadline and a long write timeout: only close() can end the call.
            var client = GrpcClient.builder(server.uri())
                    .writeTimeout(Duration.ofMinutes(5))
                    .build();
            var call = CompletableFuture.supplyAsync(
                    () -> {
                        try {
                            return client.unary("s.S", "M", LARGE);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    },
                    task -> Thread.ofVirtual().start(task));
            // The server read the first MiB and stopped: the send fills the socket buffers and blocks.
            assertTrue(stalled.await(10, TimeUnit.SECONDS));

            assertTimeoutPreemptively(Duration.ofSeconds(5), client::close);
            GrpcResponse response = call.get(5, TimeUnit.SECONDS);
            assertEquals(GrpcStatus.UNAVAILABLE, response.status(), response.toString());
        }
    }

    @Test
    void the_write_timeout_must_be_positive() {
        var builder = GrpcClient.builder(URI.create("http://127.0.0.1:1"));
        Duration zero = Duration.ZERO;
        Duration negative = Duration.ofSeconds(-1);
        assertThrows(IllegalArgumentException.class, () -> builder.writeTimeout(zero));
        assertThrows(IllegalArgumentException.class, () -> builder.writeTimeout(negative));
        assertThrows(NullPointerException.class, () -> builder.writeTimeout(null));
    }
}
