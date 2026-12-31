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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.http.h2.Http2Frame;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A call whose deadline expires must not leave its stream open on the server. Its {@code RST_STREAM(CANCEL)} waits
 * for the lock the HEADERS of the connection go out under; when that wait passes the write timeout, the client closes
 * the connection instead of dropping the reset. The tests hold that lock themselves.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class GrpcClientCancelResetTest {

    private static final Duration WRITE_TIMEOUT = Duration.ofMillis(300);

    /** Long enough for the HEADERS of the calls to reach the server before the test takes the lock. */
    private static final Duration DEADLINE = Duration.ofSeconds(1);

    private final Logger logger = Logger.getLogger(ClientConnection.class.getName());
    private final List<LogRecord> warnings = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord logRecord) {
            if (logRecord.getLevel().intValue() >= Level.WARNING.intValue()) warnings.add(logRecord);
        }

        @Override
        public void flush() {
            // nothing buffered
        }

        @Override
        public void close() {
            // nothing to release
        }
    };

    @BeforeEach
    void captureWarnings() {
        logger.addHandler(capture);
    }

    @AfterEach
    void releaseWarnings() {
        logger.removeHandler(capture);
    }

    /**
     * A server that reads {@code calls} requests and answers none, then completes {@code outcome} with {@code reset}
     * when a stream is reset, or {@code closed} when the client closes the connection.
     */
    private static FakeH2Server silentServer(int calls, CountDownLatch seen, CompletableFuture<String> outcome)
            throws IOException {
        return new FakeH2Server(conn -> {
            try {
                for (int i = 0; i < calls; i++) {
                    conn.request();
                    seen.countDown();
                }
                while (!(conn.next() instanceof Http2Frame.RstStreamFrame)) {
                    // only a reset or the end of the connection matters
                }
                outcome.complete("reset");
            } catch (IOException _) {
                outcome.complete("closed");
            }
        });
    }

    @Test
    void a_reset_that_cannot_be_written_in_time_closes_the_connection_and_ends_the_other_calls() throws Exception {
        var seen = new CountDownLatch(3);
        var outcome = new CompletableFuture<String>();
        try (var server = silentServer(3, seen, outcome);
                var connection = ClientConnection.open(server.uri(), null, 5_000, WRITE_TIMEOUT)) {
            var pending = call(connection, "Pending", Deadline.NONE);
            var first = call(connection, "First", Deadline.after(DEADLINE));
            var second = call(connection, "Second", Deadline.after(DEADLINE));
            assertTrue(seen.await(10, TimeUnit.SECONDS), "the calls never reached the server");

            ReentrantLock headers = connection.headersLock();
            headers.lock();
            try {
                assertEquals(
                        GrpcStatus.DEADLINE_EXCEEDED,
                        first.get(10, TimeUnit.SECONDS).status());
                assertEquals(
                        GrpcStatus.DEADLINE_EXCEEDED,
                        second.get(10, TimeUnit.SECONDS).status());

                GrpcResponse left = pending.get(10, TimeUnit.SECONDS);
                assertEquals(GrpcStatus.UNAVAILABLE, left.status(), left.toString());
                assertEquals(
                        "The connection to the gRPC server was closed: a cancellation could not be written within"
                                + " 300 ms",
                        left.statusMessage(),
                        left.toString());
                assertEquals("closed", outcome.get(10, TimeUnit.SECONDS));
                // Both resets gave up on the lock: only the first closed the connection and logged.
                awaitTrue(() -> !headers.hasQueuedThreads());
            } finally {
                headers.unlock();
            }
            assertEquals(1, warnings.size(), warnings.toString());
            assertEquals(
                    "could not be written within 300 ms", warnings.getFirst().getParameters()[2]);
            assertFalse(connection.acceptsCalls());
        }
    }

    @Test
    void a_reset_whose_write_fails_ends_the_connection_quietly() throws Exception {
        var seen = new CountDownLatch(1);
        var outcome = new CompletableFuture<String>();
        try (var server = silentServer(1, seen, outcome);
                var connection = ClientConnection.open(server.uri(), null, 5_000, Duration.ofSeconds(10))) {
            var first = call(connection, "First", Deadline.after(DEADLINE));
            assertTrue(seen.await(10, TimeUnit.SECONDS), "the call never reached the server");

            ReentrantLock headers = connection.headersLock();
            headers.lock();
            try {
                assertEquals(
                        GrpcStatus.DEADLINE_EXCEEDED,
                        first.get(10, TimeUnit.SECONDS).status());
                awaitTrue(headers::hasQueuedThreads); // the reset waits for the lock
                server.close(); // the connection ends under it: its write will fail
                awaitTrue(() -> !connection.acceptsCalls());
            } finally {
                headers.unlock();
            }
            awaitTrue(() -> !headers.isLocked() && !headers.hasQueuedThreads());
            assertTrue(warnings.isEmpty(), warnings.toString());
        }
    }

    @Test
    void an_interrupted_reset_closes_the_connection_once_and_says_so() throws Exception {
        var outcome = new CompletableFuture<String>();
        try (var server = silentServer(0, new CountDownLatch(0), outcome);
                var connection = ClientConnection.open(server.uri(), null, 5_000, WRITE_TIMEOUT)) {
            var stillInterrupted = new AtomicBoolean();
            Thread.ofVirtual()
                    .start(() -> {
                        Thread.currentThread().interrupt();
                        connection.sendCancel(1);
                        connection.sendCancel(3); // the connection is closed: nothing more
                        stillInterrupted.set(Thread.currentThread().isInterrupted());
                    })
                    .join();

            assertTrue(stillInterrupted.get(), "the interrupt must be kept");
            assertFalse(connection.acceptsCalls());
            assertEquals("closed", outcome.get(10, TimeUnit.SECONDS));
            assertEquals(1, warnings.size(), warnings.toString());
            assertEquals(
                    "was interrupted before it was written", warnings.getFirst().getParameters()[2]);
        }
    }

    private static CompletableFuture<GrpcResponse> call(ClientConnection connection, String method, Deadline deadline) {
        var request = GrpcRequest.builder("s.S", method).message(new byte[] {1}).build();
        return CompletableFuture.supplyAsync(
                () -> {
                    try {
                        return connection.call(request, deadline, 1_024);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                },
                task -> Thread.ofVirtual().start(task));
    }

    private static void awaitTrue(BooleanSupplier condition) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() - end < 0, "the condition never held");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
    }
}
