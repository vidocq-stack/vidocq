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

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcHandler;
import io.vidocq.transport.chappe.grpc.GrpcStatus;

import org.junit.jupiter.api.Test;

/**
 * A handler that throws ends its call {@code INTERNAL} with a fixed message: the exception's own message, which may
 * name a driver, a file or a class, stays on the server, in its log (BUG-20261210-3).
 */
class GrpcCallRunnerFailureTest {

    @Test
    void theMessageOfAnExceptionOfTheHandlerIsNotSent() {
        var call = new RecordingCall();

        run(call, _ -> {
            throw new IllegalStateException("jdbc:postgresql://db.internal:5432/orders password=s3cret");
        });

        assertEquals(GrpcStatus.INTERNAL, call.status);
        assertEquals(GrpcCallRunner.INTERNAL_ERROR_MESSAGE, call.message);
    }

    @Test
    void theMessageOfAnErrorOfTheHandlerIsNotSent() {
        var call = new RecordingCall();

        run(call, _ -> {
            throw new NoSuchMethodError("com.example.internal.Secret.method()");
        });

        assertEquals(GrpcStatus.INTERNAL, call.status);
        assertEquals(GrpcCallRunner.INTERNAL_ERROR_MESSAGE, call.message);
    }

    @Test
    void theMessageOfARequestChappeCannotReadIsSent() {
        var call = new RecordingCall();

        run(call, _ -> {
            throw new GrpcFrameException("gRPC message holds too many consecutive empty gzip members");
        });

        assertEquals(GrpcStatus.INTERNAL, call.status);
        assertEquals("gRPC message holds too many consecutive empty gzip members", call.message);
    }

    @Test
    void aHandlerThatReturnsEndsTheCallOk() {
        var call = new RecordingCall();

        run(call, _ -> {});

        assertEquals(GrpcStatus.OK, call.status);
        assertEquals("", call.message);
    }

    /** A failure of the application is logged at WARNING, with its stack: the client got "internal error". */
    @Test
    void aFailureOfALiveCallIsAWarning() {
        assertEquals(
                System.Logger.Level.WARNING,
                GrpcCallRunner.failureLevel(new IllegalStateException("bug"), false, false));
    }

    /**
     * A handler whose call was cancelled by its client, or already completed, fails on its next send or receive: that
     * failure is the end of the call, not a fault of the application, and is logged at DEBUG.
     */
    @Test
    void aFailureOnceTheCallEndedIsADebugMessage() {
        assertEquals(
                System.Logger.Level.DEBUG,
                GrpcCallRunner.failureLevel(new java.io.IOException("stream 3 reset"), false, true));
    }

    @Test
    void aFailurePastTheDeadlineOrOfAnUnreadableRequestIsADebugMessage() {
        assertEquals(System.Logger.Level.DEBUG, GrpcCallRunner.failureLevel(new IllegalStateException(), true, false));
        assertEquals(
                System.Logger.Level.DEBUG, GrpcCallRunner.failureLevel(new GrpcFrameException("bad"), false, false));
    }

    @Test
    void aHandlerThatThrowsOnceItsCallIsCancelledStillEndsItInternal() {
        var call = new RecordingCall();
        call.cancelled = true;

        run(call, _ -> {
            throw new java.io.IOException("stream 3 reset");
        });

        assertEquals(GrpcStatus.INTERNAL, call.status);
        assertEquals(GrpcCallRunner.INTERNAL_ERROR_MESSAGE, call.message);
    }

    private static void run(RecordingCall call, GrpcHandler handler) {
        GrpcCallRunner.run(
                call,
                call.completed,
                null,
                -1L,
                "test-watchdog-",
                handler,
                new GrpcInflation(new GrpcInflateBudget(), GrpcFrameReader.DEFAULT_MAX_MESSAGE_SIZE));
    }

    /** Records the status a call completes with; nothing else is used. */
    private static final class RecordingCall implements GrpcCall {
        final AtomicBoolean completed = new AtomicBoolean();
        boolean cancelled;
        int status = -1;
        String message;

        @Override
        public byte[] receive() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void send(byte[] message) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void complete(int grpcStatus, String message) {
            if (completed.compareAndSet(false, true)) {
                this.status = grpcStatus;
                this.message = message;
            }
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
            return cancelled;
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
