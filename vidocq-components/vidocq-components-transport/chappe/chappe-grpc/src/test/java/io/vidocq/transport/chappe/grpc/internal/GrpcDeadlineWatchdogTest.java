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
package io.vidocq.transport.chappe.grpc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.http.h2.Http2Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The deadline watchdog writes the call's DEADLINE_EXCEEDED status on the connection's channel. An interrupt that
 * reaches it during that write closes an interruptible channel, and with it the whole HTTP/2 connection and every
 * other stream it carries (BUG-20261213-08): once the handler is done, the watchdog is stopped without an interrupt.
 */
@Timeout(30)
class GrpcDeadlineWatchdogTest {

    @Test
    void theWatchdogIsNotInterruptedWhileItWritesTheStatus() throws Exception {
        var call = runPastTheDeadline();

        assertTrue(call.statusWritten.await(10, TimeUnit.SECONDS), "the watchdog should end its write");
        assertEquals(GrpcStatus.DEADLINE_EXCEEDED, call.status);
        assertFalse(call.interrupted, "the watchdog was interrupted during its write");
    }

    /** The connection ends the stream once the call is run: after the watchdog's status, never before it. */
    @Test
    void theCallIsRunOnceTheWatchdogWroteTheStatus() {
        var call = runPastTheDeadline();

        assertEquals(0, call.statusWritten.getCount(), "run() should wait for the watchdog's write");
    }

    /** Runs a call whose handler leaves as soon as the watchdog started to complete it, as one its cancel woke does. */
    private static SlowStatusCall runPastTheDeadline() {
        var call = new SlowStatusCall();
        GrpcCallRunner.run(
                call,
                call.completed,
                new Http2Stream(1, 65_535, 65_535),
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50),
                "test-watchdog-",
                _ -> {
                    call.completing.await();
                    call.handlerLeft.countDown();
                },
                new GrpcInflation(new GrpcInflateBudget(), GrpcFrameReader.DEFAULT_MAX_MESSAGE_SIZE));
        return call;
    }

    /** A call whose status write outlasts its handler, as a write held by a slow socket does. */
    private static final class SlowStatusCall implements GrpcCall {
        final AtomicBoolean completed = new AtomicBoolean();
        final CountDownLatch completing = new CountDownLatch(1);
        final CountDownLatch handlerLeft = new CountDownLatch(1);
        final CountDownLatch statusWritten = new CountDownLatch(1);
        // never counted down: the write holds the channel for its whole bound
        private final CountDownLatch writeDone = new CountDownLatch(1);
        volatile int status = -1;
        volatile boolean interrupted;

        @Override
        public void complete(int grpcStatus, String message) {
            if (!completed.compareAndSet(false, true)) return;
            status = grpcStatus;
            completing.countDown();
            try {
                // the write, still in progress once the handler left; an interrupt ends the wait at once
                if (!handlerLeft.await(10, TimeUnit.SECONDS)) throw new AssertionError("the handler never left");
                var _ = writeDone.await(300, TimeUnit.MILLISECONDS);
                interrupted = Thread.currentThread().isInterrupted();
            } catch (InterruptedException _) {
                interrupted = true;
                Thread.currentThread().interrupt();
            } finally {
                statusWritten.countDown();
            }
        }

        @Override
        public byte[] receive() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void send(byte[] message) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Headers metadata() {
            return Headers.builder().build();
        }

        @Override
        public void addHeader(String name, String value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void addTrailer(String name, String value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public String contentType() {
            return "application/grpc";
        }

        @Override
        public void useResponseEncoding(String encoding) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Duration> deadline() {
            return Optional.empty();
        }
    }
}
