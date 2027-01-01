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
import java.io.OutputStream;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.api.internal.HandlerFailureLog;
import io.vidocq.transport.chappe.grpc.GrpcHandler;
import io.vidocq.transport.chappe.grpc.GrpcStatus;

/**
 * The handler of a gRPC route: it checks the request, then hands the stream over to the call ({@link GrpcDispatch},
 * {@link GrpcWebDispatch}), or, for gRPC-Web over HTTP/1.1, answers a response whose body runs the call. Which
 * variants it accepts is the route's choice; the {@code content-type} of the request picks one of them.
 *
 * @param handler the handler of the calls
 * @param grpc    whether it serves {@code application/grpc[+...]} (HTTP/2 only)
 * @param grpcWeb whether it serves {@code application/grpc-web[+...]} and {@code application/grpc-web-text[+...]}
 */
public record GrpcRoute(GrpcHandler handler, boolean grpc, boolean grpcWeb) implements Handler {

    private static final System.Logger LOG = System.getLogger(GrpcRoute.class.getName());

    private static final String CONTENT_TYPE = "content-type";
    private static final String GRPC_CONTENT_TYPE = "application/grpc";
    private static final String GRPC_WEB_CONTENT_TYPE = "application/grpc-web";
    private static final String GRPC_WEB_TEXT_CONTENT_TYPE = "application/grpc-web-text";

    /** The status message of a gRPC-Web call over HTTP/1.1 whose handler threw (BUG-20261210-3). */
    static final String GRPC_INTERNAL_ERROR_MESSAGE = "internal error";

    public GrpcRoute {
        Objects.requireNonNull(handler, "handler");
        if (!grpc && !grpcWeb) throw new IllegalArgumentException("A gRPC route serves gRPC, gRPC-Web or both");
    }

    @Override
    public Response handle(Request request) {
        var ct = request.headers().firstOrNull(CONTENT_TYPE);
        if (grpcWeb && ct != null && isGrpcWebContentType(ct)) {
            return grpcWeb(request, ct);
        }
        if (!grpc) {
            return Response.of(StatusCode.UNSUPPORTED_MEDIA_TYPE);
        }
        // gRPC requires HTTP/2.
        if (request.version() != HttpVersion.HTTP_2) {
            return Response.of(StatusCode.HTTP_VERSION_NOT_SUPPORTED);
        }
        if (ct == null || !isGrpcContentType(ct) || isGrpcWebContentType(ct)) {
            return Response.of(StatusCode.UNSUPPORTED_MEDIA_TYPE);
        }
        return new GrpcDispatch(handler);
    }

    private Response grpcWeb(Request request, String ct) {
        String lower = ct.toLowerCase(Locale.ROOT);
        GrpcWebDispatch.Mode mode =
                lower.startsWith(GRPC_WEB_TEXT_CONTENT_TYPE) ? GrpcWebDispatch.Mode.TEXT : GrpcWebDispatch.Mode.BINARY;

        // In HTTP/2: the stream is handed over to the call, which emits its frames as DATA frames as it goes.
        if (request.version() == HttpVersion.HTTP_2) {
            return new GrpcWebDispatch(handler, mode);
        }

        // In HTTP/1.1: a plain response whose body runs the call, its frames written as they come, chunked: the
        // typical browser case (XHR or fetch POST).
        return Response.builder()
                .status(StatusCode.OK)
                .header(CONTENT_TYPE, GrpcWebBufferedCall.defaultContentType(mode))
                .header("grpc-accept-encoding", GrpcWebBufferedCall.acceptEncodingHeader())
                .body(Body.ofOutputStream(out -> runGrpcWebBuffered(request, out, mode, handler)))
                .build();
    }

    private static void runGrpcWebBuffered(
            Request request, OutputStream out, GrpcWebDispatch.Mode mode, GrpcHandler handler) {
        GrpcWebBufferedCall call;
        try {
            call = new GrpcWebBufferedCall(request, out, mode);
        } catch (IOException e) {
            // The body could not be read (cut short, badly framed, past its limit, too slow): the connection closes
            // after a failed body read, and the response, already started, just ends. Logged as any failed body read
            // is, without the request's bytes (BUG-20270101-105).
            LOG.log(System.Logger.Level.DEBUG, "gRPC-Web request body not read: {0}", e.toString());
            return;
        }
        // The call is cancelled and ends DEADLINE_EXCEEDED at its grpc-timeout, as over HTTP/2 (BUG-20270101-104).
        var handlerDone = new CountDownLatch(1);
        Thread watchdog = startWatchdog(call, handlerDone);
        try {
            handler.handle(call);
            if (!call.isCompleted()) {
                call.complete(GrpcStatus.OK, "");
            }
        } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
            // A class that does not link fails the call as an exception does, never leaves it open (CHAPPE-054).
            String message = grpcWebFailureMessage(request, e);
            if (!call.isCompleted()) {
                try {
                    call.complete(GrpcStatus.INTERNAL, message);
                } catch (IOException _) {
                    // lost connection
                }
            }
        } finally {
            handlerDone.countDown();
            awaitWatchdog(watchdog);
        }
    }

    /** The thread that expires {@code call} at its deadline, unless {@code handlerDone} is counted down first. */
    private static Thread startWatchdog(GrpcWebBufferedCall call, CountDownLatch handlerDone) {
        Optional<Duration> left = call.deadline();
        if (left.isEmpty()) return null;
        return Thread.ofVirtual().name("chappe-grpcweb-http1-deadline").start(() -> {
            try {
                if (!handlerDone.await(left.get().toNanos(), TimeUnit.NANOSECONDS)) call.expire();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** Waits for the watchdog to end, as it may be writing the status: the response body closes after it. */
    private static void awaitWatchdog(Thread watchdog) {
        if (watchdog == null) return;
        try {
            watchdog.join();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The status message of a gRPC-Web call over HTTP/1.1 whose handler threw {@code failure}, which this logs: a
     * request the call could not read keeps its message, written by Chappe, logged at DEBUG; any other failure is the
     * application's, logged as the failure of any handler, and the client gets {@link #GRPC_INTERNAL_ERROR_MESSAGE},
     * not the exception's message, which may name a driver, a file or a class (BUG-20261210-3). That log is one line
     * at WARNING, the path and the message escaped and cut, the WARNING lines rationed, the stack trace at DEBUG: a
     * client may make a handler fail once per request (BUG-20261216-16).
     */
    static String grpcWebFailureMessage(Request request, Throwable failure) {
        if (failure instanceof GrpcWebBufferedCall.FrameException) {
            LOG.log(System.Logger.Level.DEBUG, "gRPC-Web request refused: {0}", failure.getMessage());
            return failure.getMessage();
        }
        HandlerFailureLog.log(
                LOG, "gRPC-Web handler", request.method(), request.path(), failure, "call ended INTERNAL");
        return GRPC_INTERNAL_ERROR_MESSAGE;
    }

    private static boolean isGrpcContentType(String ct) {
        return ct.regionMatches(true, 0, GRPC_CONTENT_TYPE, 0, GRPC_CONTENT_TYPE.length());
    }

    private static boolean isGrpcWebContentType(String ct) {
        return ct.regionMatches(true, 0, GRPC_WEB_CONTENT_TYPE, 0, GRPC_WEB_CONTENT_TYPE.length());
    }
}
