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

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import io.vidocq.transport.chappe.api.internal.HandlerFailureLog;
import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcHandler;
import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.http.h2.Http2Stream;

/**
 * The handler execution loop shared by {@link GrpcCallImpl} and {@link GrpcWebCallImpl}: the
 * handler runs, a call it leaves open is completed, and an optional deadline watchdog ends a call
 * that outlives its {@code grpc-timeout}. The CAS on the call's {@code completed} flag guarantees
 * that at most one final status is emitted.
 */
final class GrpcCallRunner {

    /** Header carrying the codec of a message body. */
    static final String GRPC_ENCODING = "grpc-encoding";

    /** Codecs advertised by the server in {@code grpc-accept-encoding}. */
    static final String SERVER_ACCEPT_ENCODING = "identity, gzip";

    /**
     * The message of the INTERNAL status of a call whose handler threw: the exception's own message, which may name a
     * driver, a file or a class, stays in the server's log (BUG-20261210-3).
     */
    static final String INTERNAL_ERROR_MESSAGE = "internal error";

    private static final String DEADLINE_EXCEEDED_MESSAGE = "deadline exceeded";

    /** The message of the UNAVAILABLE status of a call cut by {@code streamIdleTimeout} (BUG-20261210-84). */
    static final String STREAM_IDLE_MESSAGE = "stream idle timeout";

    private static final long IDLE_LOG_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    // When a call cut for its idle stream was last said at INFO, if one was.
    private static final AtomicLong LAST_IDLE_LOG_NANOS = new AtomicLong();
    private static final AtomicBoolean IDLE_LOGGED = new AtomicBoolean();

    private static final System.Logger LOG = System.getLogger(GrpcCallRunner.class.getName());

    private GrpcCallRunner() {}

    /** The message of the UNIMPLEMENTED status sent for a request codec the server cannot read. */
    static String unsupportedEncodingMessage(String clientEncoding) {
        return GRPC_ENCODING + " '" + clientEncoding + "' not supported (accepted: " + SERVER_ACCEPT_ENCODING + ")";
    }

    /** Completes {@code call}; a lost connection leaves nothing to report it to. */
    static void completeQuietly(GrpcCall call, int status, String message) {
        try {
            call.complete(status, message);
        } catch (IOException _) {
            // lost connection: nothing more can reach the client
        }
    }

    /**
     * Reads the next message of {@code call}. The handler asks for it, so the one before is no longer
     * charged to the connection's {@link GrpcInflateBudget}. One past the size limit, or past what the
     * budget has left, ends the call with {@link GrpcStatus#RESOURCE_EXHAUSTED} before the handler sees
     * the exception, so that whatever the handler does with it, the status stands.
     */
    static byte[] receive(GrpcCall call, GrpcInflation inflation, GrpcFrameReader reader, InputStream body)
            throws IOException {
        inflation.releaseHeld();
        try {
            return reader.readMessage(body);
        } catch (GrpcMessageTooLargeException e) {
            completeQuietly(call, GrpcStatus.RESOURCE_EXHAUSTED, e.getMessage());
            throw e;
        }
    }

    /**
     * Runs {@code handler} on {@code call}. A handler that returns without completing the call
     * completes it with OK; one that throws completes it with INTERNAL and {@link #INTERNAL_ERROR_MESSAGE}, the
     * failure logged at WARNING in one rationed line, its stack trace at DEBUG, unless it is a
     * {@link GrpcFrameException}: Chappe could not read the request, and says why, or its stream was cut by
     * {@code streamIdleTimeout}: UNAVAILABLE then.
     * <p>
     * With a deadline ({@code deadlineNanoTime >= 0}), a watchdog virtual thread runs in parallel:
     * on expiry it cancels the stream (unblocking {@link GrpcCall#receive()}) and then attempts
     * {@link GrpcCall#complete} with {@link GrpcStatus#DEADLINE_EXCEEDED}. Once the handler is done, the watchdog is
     * told so, never interrupted: an interrupt that reached it while it writes the status would close an
     * interruptible channel, and with it the whole connection (BUG-20261213-08). This method returns once the
     * watchdog ended, its status written: the connection then ends the stream after it, never before.
     * <p>
     * Once the handler is done, however it ended, the call's share of the connection's
     * {@link GrpcInflateBudget} is given back, before the status this method sends.
     *
     * @param watchdogName the name prefix of the watchdog thread, followed by the stream id
     * @param inflation    the call's share of the connection's inflate budget
     */
    static void run(
            GrpcCall call,
            AtomicBoolean completed,
            Http2Stream stream,
            long deadlineNanoTime,
            String watchdogName,
            GrpcHandler handler,
            GrpcInflation inflation) {
        var handlerDone = new CountDownLatch(1);
        CompletableFuture<Void> watchdogEnded = deadlineNanoTime >= 0L
                ? startWatchdog(call, completed, stream, deadlineNanoTime, watchdogName, handlerDone)
                : null;
        try {
            handle(handler, call, inflation);
            if (!completed.get()) {
                call.complete(GrpcStatus.OK, "");
            }
        } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
            // A class that does not link fails the call as an exception does, never leaves it open (CHAPPE-054).
            // Past the deadline, the failure is most likely the watchdog's cancel (a send it woke
            // fails): the call ended for its deadline, whichever thread completes it first.
            boolean pastDeadline = deadlineNanoTime >= 0L && System.nanoTime() - deadlineNanoTime >= 0L;
            handlerFailed(call, completed, stream, e, pastDeadline);
        } finally {
            handlerDone.countDown();
            // join() waits without being interrupted: an interrupt of this thread stays set for its caller
            if (watchdogEnded != null) watchdogEnded.join();
        }
    }

    /**
     * Ends a call whose handler threw {@code failure}: UNAVAILABLE when that is the read that found its stream idle,
     * DEADLINE_EXCEEDED past its deadline, INTERNAL otherwise, unless the call was already completed.
     */
    private static void handlerFailed(
            GrpcCall call, AtomicBoolean completed, Http2Stream stream, Throwable failure, boolean pastDeadline) {
        // A call without an HTTP/2 stream has no idle bound. A failure of the handler that is not the idle read's is
        // the application's, even once the stream went idle.
        if (!pastDeadline && stream != null && stream.endedByIdleTimeout(failure)) {
            idleCallEnded(call, completed, stream, failure);
            return;
        }
        String message = failureMessage(failure, pastDeadline, completed.get() || call.isCancelled(), stream);
        if (!completed.get()) {
            completeQuietly(call, pastDeadline ? GrpcStatus.DEADLINE_EXCEEDED : GrpcStatus.INTERNAL, message);
        }
    }

    /**
     * The handler failed once its stream moved no DATA either way for {@code streamIdleTimeout}: the call ends with
     * {@link GrpcStatus#UNAVAILABLE}, which a client may retry, not with INTERNAL, which says the server failed
     * (BUG-20261210-84). Said at INFO, at most once a minute; the other cuts at DEBUG.
     */
    private static void idleCallEnded(GrpcCall call, AtomicBoolean completed, Http2Stream stream, Throwable failure) {
        long now = System.nanoTime();
        long last = LAST_IDLE_LOG_NANOS.get();
        boolean logNow = (!IDLE_LOGGED.get() || now - last >= IDLE_LOG_INTERVAL_NANOS)
                && LAST_IDLE_LOG_NANOS.compareAndSet(last, now);
        if (logNow) {
            IDLE_LOGGED.set(true);
            LOG.log(
                    System.Logger.Level.INFO,
                    "gRPC call on HTTP/2 stream {0} ended UNAVAILABLE: no DATA either way for"
                            + " streamIdleTimeout; raise it for calls that stay silent longer (logged at most once a minute)",
                    stream.streamId());
        } else {
            LOG.log(System.Logger.Level.DEBUG, "gRPC call ended for its idle stream", failure);
        }
        if (!completed.get()) {
            completeQuietly(call, GrpcStatus.UNAVAILABLE, STREAM_IDLE_MESSAGE);
        }
    }

    /**
     * The status message of a call whose handler threw {@code failure}, which this logs at {@link #failureLevel}: a
     * request Chappe could not read keeps its message, written by Chappe; past the deadline the message says so; any
     * other failure gets {@link #INTERNAL_ERROR_MESSAGE}, whatever the exception's own message holds. A failure of the
     * application is logged as any handler's: one line at WARNING, its path and message escaped and cut, the WARNING
     * lines rationed, the stack trace at DEBUG; a client may make a handler fail once per call (BUG-20261216-16).
     *
     * @param callEnded whether the call was completed or cancelled before the handler threw
     * @param stream    the call's HTTP/2 stream, which names its request; {@code null} for a call without one
     */
    private static String failureMessage(
            Throwable failure, boolean pastDeadline, boolean callEnded, Http2Stream stream) {
        System.Logger.Level level = failureLevel(failure, pastDeadline, callEnded);
        if (pastDeadline) {
            LOG.log(level, "gRPC handler failed past its deadline", failure);
            return DEADLINE_EXCEEDED_MESSAGE;
        }
        if (failure instanceof GrpcFrameException) {
            LOG.log(level, "gRPC request refused: {0}", failure.getMessage());
            return failure.getMessage();
        }
        if (level == System.Logger.Level.WARNING) {
            var request = stream == null ? null : stream.request();
            HandlerFailureLog.log(
                    LOG,
                    "gRPC handler",
                    request == null ? "POST" : request.method(),
                    request == null ? null : request.path(),
                    failure,
                    "call ended INTERNAL");
        } else {
            LOG.log(level, "gRPC handler failed", failure);
        }
        return INTERNAL_ERROR_MESSAGE;
    }

    /**
     * WARNING for a failure of the application; DEBUG for a request Chappe could not read, a failure past the
     * deadline, and a failure once the call ended: a client that cancels its call, or resets its stream, makes the
     * handler's next send or receive throw, which is the end of the call, not a fault of the application.
     */
    static System.Logger.Level failureLevel(Throwable failure, boolean pastDeadline, boolean callEnded) {
        return pastDeadline || callEnded || failure instanceof GrpcFrameException
                ? System.Logger.Level.DEBUG
                : System.Logger.Level.WARNING;
    }

    /**
     * The call is being completed: its client gets its status, and the call no longer holds the share of its last
     * message. Unless its stream was cancelled, by a reset of the peer or by the deadline watchdog before it
     * completes the call: the handler may still run with that message, and its end gives the share back.
     */
    static void completing(GrpcInflation inflation, Http2Stream stream) {
        if (!stream.isCancelled()) inflation.end();
    }

    /** Runs the handler, then gives back what the call holds of the budget, whether it returned or threw. */
    private static void handle(GrpcHandler handler, GrpcCall call, GrpcInflation inflation) throws Exception {
        try {
            handler.handle(call);
        } finally {
            inflation.end();
        }
    }

    /** Starts the watchdog of {@code call}; the future completes once it ended, whatever it did. */
    private static CompletableFuture<Void> startWatchdog(
            GrpcCall call,
            AtomicBoolean completed,
            Http2Stream stream,
            long deadline,
            String watchdogName,
            CountDownLatch handlerDone) {
        var ended = new CompletableFuture<Void>();
        Thread.ofVirtual().name(watchdogName + stream.streamId()).start(() -> {
            try {
                enforceDeadline(call, completed, stream, deadline, handlerDone);
            } finally {
                ended.complete(null);
            }
        });
        return ended;
    }

    /** Waits for the deadline, then ends a call still open, unless the handler is done first. */
    private static void enforceDeadline(
            GrpcCall call, AtomicBoolean completed, Http2Stream stream, long deadline, CountDownLatch handlerDone) {
        try {
            long waitNanos = deadline - System.nanoTime();
            if (waitNanos > 0L && handlerDone.await(waitNanos, TimeUnit.NANOSECONDS)) return;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return;
        }
        if (completed.get()) return;
        // Cancel the stream first: it unblocks a handler stuck in receive() and toggles
        // isCancelled() for polling loops. A cancel for the deadline, not a reset: the status still goes out.
        stream.expire();
        completeQuietly(call, GrpcStatus.DEADLINE_EXCEEDED, DEADLINE_EXCEEDED_MESSAGE);
    }
}
