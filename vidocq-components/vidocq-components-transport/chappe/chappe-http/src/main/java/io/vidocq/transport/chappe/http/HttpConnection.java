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
package io.vidocq.transport.chappe.http;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import io.vidocq.transport.chappe.api.*;
import io.vidocq.transport.chappe.api.internal.HandlerFailureLog;
import io.vidocq.transport.chappe.api.internal.LogText;
import io.vidocq.transport.chappe.api.internal.TakeoverRefusalLog;
import io.vidocq.transport.chappe.http.internal.Causes;
import io.vidocq.transport.chappe.http.internal.HostSyntax;
import io.vidocq.transport.chappe.http.internal.LingeringClose;
import io.vidocq.transport.chappe.http.internal.RequestTargets;
import io.vidocq.transport.chappe.http.takeover.Http1Handover;
import io.vidocq.transport.chappe.http.takeover.Http1Takeover;
import io.vidocq.transport.chappe.http.takeover.Http2Takeover;

/**
 * HTTP/1.1 connection handler — keep-alive loop.
 * <p>
 * Executed on a virtual thread by {@code chappe-core}.
 * Orchestrates: parse → body setup → dispatch handler → write response → loop.
 */
public final class HttpConnection {

    private static final System.Logger LOG = System.getLogger(HttpConnection.class.getName());
    private static final String HOST = "Host";

    private static final int BUFFER_SIZE = 16 * 1024; // 16 KB

    /** The bytes a request body must bring, within {@code readTimeout}, for its next wait to get the whole of it. */
    private static final int MIN_BODY_PROGRESS_BYTES = 1_024;

    private final ReadableByteChannel readChannel;
    /** The one thread that bounds this connection's waits: the next request, a body read, a response write. */
    private final ConnectionWatchdog watchdog;
    /** {@code config.idleTimeout()} in nanoseconds, the bound of the wait for a next request. */
    private final long idleTimeoutNanos;
    /** {@link #readChannel} bounded by {@code readTimeout}: request bodies are read from it (CHAPPE-022). */
    private final ReadableByteChannel bodyChannel;
    /**
     * {@link #bodyChannel} itself when {@code readTimeout} bounds a request body by the progress it makes, {@code
     * null} when there is no such timeout: restarted for each request that has a body (BUG-20270101-101).
     */
    private final TimedReadChannel bodyProgress;
    /**
     * {@link #readChannel} bounded as a whole by {@code readTimeout}, from the first byte of each request head
     * (BUG-20261203-24); {@code null} when {@code readTimeout} disables the bound.
     */
    private final TimedReadChannel headChannel;
    /**
     * {@link #readChannel} bounded by {@code readTimeout} for each framing element of a chunked body (BUG-20261204-05);
     * {@code null} when {@code readTimeout} disables the bound.
     */
    private final TimedReadChannel framingChannel;
    /**
     * {@link #readChannel} for the drain of a body the handler left unread (BUG-20261204-05): no read starts once
     * {@code readTimeout} has passed since the drain started, and each read is bounded by {@code readTimeout}, so the
     * drain ends within twice {@code readTimeout}; {@code null} when {@code readTimeout} disables the bound.
     */
    private final TimedReadChannel drainChannel;

    private final WritableByteChannel writeChannel;
    private final Closeable closeable;
    private final Handler handler;
    private final ServerConfig config;
    private final ByteBuffer readBuffer;
    private final ByteBuffer writeBuffer;
    private final HttpRequestParser parser;
    private final HttpResponseWriter writer;
    private final HttpRequestImpl request;
    private final RequestContext context;
    private volatile boolean open = true;
    // The server stops (BUG-20261211-67): no request is read after the one in progress. The connection waits for the
    // first byte of its next request while awaitingRequest holds.
    private volatile boolean stopping;
    private volatile boolean awaitingRequest;
    // When the connection began to wait for its next request, on System.nanoTime(); read while awaitingRequest holds.
    private volatile long idleSinceNanos;
    // Whether a whole request head was read on this connection: only then is it a kept-alive connection.
    private volatile boolean servedARequest;
    /** Counted down when {@link #run()} left its exchanges: the last response, if any, is out. */
    private final CountDownLatch ended = new CountDownLatch(1);

    /** Set when the loop ends after a response on a live connection: close in stages. */
    private boolean lingerOnClose;

    /**
     * How long the connection waits, once its channel is closed, for a read of a request body in progress
     * on another thread to let go of the read buffer (BUG-20261205-105).
     */
    private static final long BODY_DETACH_BOUND_NANOS = TimeUnit.SECONDS.toNanos(2);

    /**
     * The body of the current request, which a thread other than this one may read: detached before the
     * read buffer serves another request or goes back to the server's pool (BUG-20261205-105).
     */
    private RequestBodyInputStream bodyInUse;

    /** Whether nothing reads or writes this connection's buffers any more once {@link #run()} returned. */
    private volatile boolean buffersReusable;

    // --- Client-disconnect probe (Request.onDisconnect) ---
    private volatile boolean bodyPending;
    private volatile boolean probeArmed;
    private volatile Runnable disconnectCallback;
    private volatile Thread probeThread;
    /** Set when a probe thread outlived its disarm: it may still read into the read buffer. */
    private volatile boolean probeOutlived;
    /** The wait of the probe between two reads of the socket. */
    private volatile Duration probePeriod = Duration.ofMillis(100);

    /**
     * The channels a connection reads from, writes to and closes: the socket itself in clear text, the
     * {@link SslHandler} over TLS.
     */
    public record Channels(ReadableByteChannel read, WritableByteChannel write, Closeable closeable) {

        /** The three roles played by one channel. */
        public static <C extends ReadableByteChannel & WritableByteChannel> Channels of(C channel) {
            return new Channels(channel, channel, channel);
        }
    }

    public HttpConnection(SocketChannel channel, Handler handler, ServerConfig config) {
        this(Channels.of(channel), ConnectionInfo.of(channel, null), handler, config, null, null);
    }

    public HttpConnection(SocketChannel channel, Handler handler, ServerConfig config, ByteBuffer prefilledBuffer) {
        this(Channels.of(channel), ConnectionInfo.of(channel, null), handler, config, prefilledBuffer, null);
    }

    /**
     * Full constructor: separate channels (an {@link SslHandler} over TLS) and the connection
     * metadata every request of this connection reports.
     */
    public HttpConnection(
            Channels channels,
            ConnectionInfo connectionInfo,
            Handler handler,
            ServerConfig config,
            ByteBuffer prefilledBuffer,
            ByteBuffer writeBuffer) {
        this(channels, connectionInfo, handler, config, prefilledBuffer, writeBuffer, OpenFiles.unlimited());
    }

    /**
     * Constructor of a server's connection: {@code openFiles} counts the files the server holds open at once, for every
     * connection, and is what a handler of this connection takes its file from ({@link Request#openFiles()}). A
     * connection serves one request at a time, so it holds at most one file of its own.
     */
    public HttpConnection(
            Channels channels,
            ConnectionInfo connectionInfo,
            Handler handler,
            ServerConfig config,
            ByteBuffer prefilledBuffer,
            ByteBuffer writeBuffer,
            OpenFiles openFiles) {
        this.readChannel = channels.read();
        this.writeChannel = channels.write();
        this.closeable = channels.closeable();
        this.handler = handler;
        this.config = config;
        this.watchdog = new ConnectionWatchdog(closeable);
        this.idleTimeoutNanos = ConnectionWatchdog.nanos(config.idleTimeout());
        this.bodyProgress = TimedReadChannel.makingProgress(
                readChannel, watchdog, config.readTimeout(), "Request body", MIN_BODY_PROGRESS_BYTES);
        this.bodyChannel = bodyProgress != null ? bodyProgress : readChannel;
        this.headChannel = TimedReadChannel.total(readChannel, watchdog, config.readTimeout(), "Request head");
        this.framingChannel =
                TimedReadChannel.total(readChannel, watchdog, config.readTimeout(), "Chunked request body framing");
        this.drainChannel =
                TimedReadChannel.startingWithin(readChannel, watchdog, config.readTimeout(), "Request body drain");
        if (prefilledBuffer != null) {
            this.readBuffer = prefilledBuffer;
        } else {
            this.readBuffer = ByteBuffer.allocateDirect(BUFFER_SIZE);
            readBuffer.flip();
        }
        this.writeBuffer = writeBuffer != null ? writeBuffer : ByteBuffer.allocateDirect(BUFFER_SIZE);
        this.parser = new HttpRequestParser();
        this.writer = new HttpResponseWriter(config.exposeBuildInfo());
        writer.boundWritesBy(watchdog);
        this.request = new HttpRequestImpl();
        this.context = new RequestContext(request);

        // Connection-level metadata, once: reset() keeps it across keep-alive requests.
        request.initConnectionInfo(connectionInfo);
        request.initOpenFiles(openFiles);
        request.disconnectArmer(this::armDisconnectProbe);
    }

    /**
     * Entry point — called by chappe-core on a virtual thread.
     * Loops until the connection is closed or an error occurs.
     */
    public void run() {
        try {
            boolean next = true;
            while (next && open) {
                next = exchange();
            }
        } catch (IOException _) {
            // Lost connection — silent
            lingerOnClose = false;
        } finally {
            // The exchanges are over: the last response, if any, is out. The close below, lingering or not, is
            // not waited for by a server that stops.
            ended.countDown();
            // The lingering close reads through the read buffer: a request body another thread may
            // still read lets go of it first, or the connection closes at once instead, which also
            // ends a read blocked on the channel (BUG-20261205-105).
            if (lingerOnClose && detachBody(0)) {
                lingeringClose();
            } else {
                close();
            }
            buffersReusable = detachBody(BODY_DETACH_BOUND_NANOS) && !probeOutlived;
        }
    }

    /**
     * Waits up to {@code nanos} until {@link #run()} left its exchanges: the response in progress, if any, was
     * written, and the connection closes. Used by a server that stops, after {@link #shutdownGracefully()}, to let
     * that response out before it closes the sockets.
     *
     * @return whether the exchanges ended within {@code nanos}; {@code false} once interrupted
     */
    public boolean awaitEnded(long nanos) {
        try {
            return ended.await(nanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Whether the read and write buffers this connection was given may serve another connection, once
     * {@link #run()} returned: no request body stream nor disconnect probe can touch them any more. The
     * server gives them back to its pool only then; otherwise the garbage collector frees them, once the
     * stream that still holds them is gone (BUG-20261205-105).
     */
    public boolean buffersReusable() {
        return buffersReusable;
    }

    /**
     * Detaches the body of the current request from the read buffer and the channel (see
     * {@link RequestBodyInputStream#detach}); {@code false} when a read in progress on another thread
     * still held them after {@code timeoutNanos}.
     */
    private boolean detachBody(long timeoutNanos) {
        RequestBodyInputStream body = bodyInUse;
        if (body == null) return true;
        if (!body.detach(timeoutNanos)) return false;
        bodyInUse = null;
        return true;
    }

    /**
     * One request/response exchange on the connection.
     *
     * @return {@code true} when the connection may serve a next request; {@code false} when it must
     *         close ({@link #lingerOnClose} tells how) or was taken over by an upgrade
     */
    private boolean exchange() throws IOException {
        parser.reset();
        request.reset();

        // 0-2. Request head: idle wait, request-line and headers, Host header.
        if (!readRequestHead()) {
            return false;
        }

        // 3. Setup body. It reads nothing yet, so a refused body (a bad or oversized
        // Content-Length) is answered with its final status instead of 100 Continue.
        RequestBodyInputStream bodyStream;
        try {
            bodyStream = setupBody();
        } catch (BadBodyException e) {
            sendError(e.status(), e.getMessage());
            return false;
        }

        // 4. Expect: 100-continue (RFC 9110 §10.1.1)
        if (expectsContinue(bodyStream)) {
            sendContinue();
        }
        if (bodyStream != null) {
            request.body = Body.of(bodyStream, contentLength());
        }
        bodyInUse = bodyStream;
        bodyPending = bodyStream != null;

        // 5. Dispatch to handler with ScopedValue binding
        boolean requestKeepAlive = isKeepAlive();
        Response handled = dispatch(bodyStream);
        // A failed body read closes the connection after the response (step 7): the response says so,
        // whatever answered, the handler or a 400 or 413 for a body it let escape.
        boolean keepAlive = requestKeepAlive
                && !stopping
                && (bodyStream == null || !bodyReadFailed(bodyStream))
                && !closeDelimits(handled);

        // From here on, the handler's response body is released on every exit: written,
        // failed while writing the head or the body, never read (HEAD, 204, 304), or
        // replaced. A live body's producer must never wait for a reader that is gone. A release
        // that waits for its producer may arm the disconnect probe (Request.onDisconnect); the
        // probe stops with the release, before the connection is read again (BUG-20261205-101).
        try {
            if (!respond(handled, bodyStream, keepAlive)) {
                return false;
            }
        } finally {
            try {
                releaseBody(handled);
            } finally {
                disarmDisconnectProbe();
            }
        }

        // A release interrupted (the server stops) may have returned before the producer it waited
        // for: the connection closes instead of parsing a next request into the request that
        // producer may still read (BUG-20261205-101). A release that returned on its own is the end
        // of the exchange: requests pipelined before the client half-closed are served.
        if (Thread.currentThread().isInterrupted() || probeOutlived) {
            lingerOnClose = false;
            return false;
        }

        if (!afterResponse(bodyStream, keepAlive)) return false;
        // The next request is read through the buffer this body reads: no other thread reads the
        // body any more (BUG-20261205-105).
        if (!detachBody(BODY_DETACH_BOUND_NANOS)) {
            lingerOnClose = false;
            return false;
        }
        return true;
    }

    /**
     * Steps 0 to 2: waits for the next request, parses its request-line and headers, and checks
     * its Host header.
     *
     * @return {@code false} when the connection must close: EOF, idle timeout, or a malformed
     *         request already answered
     */
    private boolean readRequestHead() throws IOException {
        // 0. Idle wait: block at most config.idleTimeout() for the first
        // byte of the next request. SO_TIMEOUT is a silent no-op on
        // blocking SocketChannel reads, so without this an idle
        // keep-alive (or never-sending) client held the connection
        // forever. Clients reading the response to EOF also rely on
        // this close (Servlet TCK 6.1.0 TrailerTest). Over TLS too (BUG-20261203-24).
        if (!awaitNextRequest()) {
            return false;
        }

        // 1. Parse request (request-line + headers). From its first byte, the head must arrive whole
        // within readTimeout: a bound per read would let a client send one byte just under it, again
        // and again, and keep the connection for ever (BUG-20261203-24). A deadline that fires closes
        // the connection, and the read throws: run() ends it without a response.
        ParseResult result;
        ReadableByteChannel headSource = headChannel != null ? headChannel.restart() : readChannel;
        try {
            result = parser.parse(readBuffer, headSource, request, config);
        } catch (ParseException e) {
            sendError(e.statusCode(), e.getMessage());
            return false;
        }
        if (result == ParseResult.CONNECTION_CLOSED) {
            return false;
        }

        // 2. Host header (RFC 9110 §7.2, RFC 9112 §3.2): required in HTTP/1.1, at most one, and host[:port] in
        // every version. uri() is built from it: a '/', '?' or '#' in it moved the path of uri() away from the one
        // the router matched (BUG-20261205-86).
        String hostError = hostError(request);
        if (hostError != null) {
            sendError(StatusCode.BAD_REQUEST, hostError);
            return false;
        }
        String targetError = absoluteFormHostError(request);
        if (targetError != null) {
            sendError(StatusCode.BAD_REQUEST, targetError);
            return false;
        }
        servedARequest = true;
        return true;
    }

    /**
     * An absolute-form target names the host of the request (RFC 9112 §3.2.2), as {@code uri()} does: a {@code Host}
     * that names another authority is refused, where RFC 9112 lets a server ignore it, as Tomcat does by default, so
     * that a front proxy that routes on {@code Host} and the handler never see two hosts for one request. An HTTP/1.0
     * request without {@code Host} gets the authority of the target as its {@code Host} (BUG-20261209-119).
     *
     * @return why the request is refused, or {@code null}
     */
    private static String absoluteFormHostError(HttpRequestImpl request) {
        String targetAuthority = RequestTargets.absoluteFormAuthority(request.rawUri);
        if (targetAuthority == null) return null;
        String host = request.headers().firstOrNull(HOST);
        if (host == null) {
            request.addHeader(HOST, targetAuthority);
            return null;
        }
        return RequestTargets.hostNamesTargetAuthority(host, request.rawUri)
                ? null
                : "Host does not match the request target";
    }

    /** Why the {@code Host} header of {@code request} is refused, or {@code null} when it is fine. */
    private static String hostError(HttpRequestImpl request) {
        var hostValues = request.headers().all(HOST);
        if (hostValues.isEmpty()) {
            return request.version() == HttpVersion.HTTP_1_1 ? "Missing Host header" : null;
        }
        if (hostValues.size() > 1) return "Multiple Host headers";
        // The value is not echoed: it is the client's, and the reason is enough.
        return HostSyntax.isHost(hostValues.getFirst()) ? null : "Invalid Host header";
    }

    /**
     * Whether the request waits for {@code 100 Continue} before it sends its body (RFC 9110 §10.1.1): an
     * HTTP/1.1 request with {@code Expect: 100-continue} and a body. An HTTP/1.0 expectation is ignored, and a
     * request whose framing says no content follows gets its final response alone (BUG-20261203-24).
     */
    private boolean expectsContinue(RequestBodyInputStream bodyStream) {
        return bodyStream != null
                && request.version() == HttpVersion.HTTP_1_1
                && "100-continue".equalsIgnoreCase(request.headers().firstOrNull("Expect"));
    }

    /**
     * Sends {@code 100 Continue} before the handler reads the body. Each write is bounded by {@code writeTimeout},
     * as every other write of the connection: a client that pipelines such requests and never reads fills the send
     * buffer, and an unbounded write held the connection's thread for good (BUG-20261203-24). At the deadline the
     * watchdog closes the connection and the write throws.
     */
    private void sendContinue() throws IOException {
        var continueBytes = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        var buf = ByteBuffer.wrap(continueBytes);
        var timed = TimedWriteChannel.of(writeChannel, watchdog, config.writeTimeout());
        while (buf.hasRemaining()) {
            timed.write(buf);
        }
    }

    /**
     * Step 5: calls the handler with {@link RequestContext#CURRENT} bound; never throws. A failure of the
     * application is answered and logged: an exception, but also a class that does not link, a failed
     * assertion or a recursion too deep, which would otherwise end the connection without a response
     * (CHAPPE-054). Only an error of the virtual machine itself, such as running out of memory, goes on.
     */
    private Response dispatch(RequestBodyInputStream bodyStream) {
        try {
            return ScopedValue.where(RequestContext.CURRENT, context).call(() -> handler.handle(request));
        } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
            // Nothing is written yet: a cap failure that escapes the handler, as is or wrapped,
            // is answered 413 as over HTTP/2, and the connection closes after it (step 7).
            if (bodyTooLarge(e, bodyStream)) {
                return Response.of(StatusCode.PAYLOAD_TOO_LARGE);
            }
            // A body that breaks its framing or the bounds of its trailers is the client's error, not the
            // application's: 400, and a line at DEBUG, not a stack trace at WARNING (BUG-20261205-85). Only
            // when that failure is what escapes, as is or wrapped: a handler that caught it, then failed for
            // another reason, has a bug of its own, answered 500 and logged.
            // The DEBUG lines below name the method and the class of the failure, no value of the request: neither
            // its path nor a message that may quote a byte of its body (BUG-20261210-48).
            if (Causes.isA(e, RequestBodyInputStream.MalformedBodyException.class)) {
                LOG.log(
                        System.Logger.Level.DEBUG,
                        () -> "The " + request.method() + " request body is malformed, answered 400");
                return Response.of(StatusCode.BAD_REQUEST);
            }
            // A body cut short (an EOFException: the client closed before the end its framing announced), or a read
            // the connection failed (a reset, a read deadline), is the client's failure too: 400 and a line at
            // DEBUG, not a 500 and a stack trace at WARNING for each request of a client that drops its connections
            // (BUG-20261209-120). Only when the very exception that failed the read escapes, as is or wrapped.
            IOException readFailure = bodyStream == null ? null : bodyStream.readFailure();
            if (Causes.holds(e, readFailure)) {
                StatusCode status = bodyReadFailureStatus(readFailure);
                LOG.log(
                        System.Logger.Level.DEBUG,
                        () -> "The " + request.method() + " request body could not be read ("
                                + readFailure.getClass().getName() + "), answered " + status.code());
                return Response.of(status);
            }
            // The path escaped and cut, the stack trace at DEBUG, the WARNING lines rationed (BUG-20261213-01).
            HandlerFailureLog.log(LOG, request.method(), request.path(), e);
            return Response.builder()
                    .status(StatusCode.INTERNAL_SERVER_ERROR)
                    .body("Internal Server Error")
                    .build();
        } finally {
            // The probe shares the parse buffer: it must be fully stopped
            // before the loop resumes channel reads (next request parse,
            // WebSocket takeover) or response writing.
            disarmDisconnectProbe();
        }
    }

    /**
     * The status a failed read of the request body is answered with, once it escapes the handler: {@code 400}, the
     * client's failure (BUG-20261209-120), but for a read interrupted, which is what the server does to its handlers
     * when it stops: {@code 503}, as over HTTP/2 (BUG-20261210-147). Over HTTP/1.1 the interrupt closes the channel the
     * read waits on, a {@link ClosedByInterruptException}, which was answered {@code 400}
     * (BUG-20261211-61). A read past its deadline, a {@link SocketTimeoutException}, stays the client's.
     */
    static StatusCode bodyReadFailureStatus(IOException readFailure) {
        boolean interrupted = readFailure instanceof ClosedByInterruptException
                || (readFailure instanceof InterruptedIOException && !(readFailure instanceof SocketTimeoutException));
        return interrupted ? StatusCode.SERVICE_UNAVAILABLE : StatusCode.BAD_REQUEST;
    }

    /**
     * Step 6: answers the request with the handler's response, or hands the connection over to an
     * upgrade.
     *
     * @return {@code false} when the connection must close or was taken over
     */
    private boolean respond(Response handled, RequestBodyInputStream bodyStream, boolean keepAlive) throws IOException {
        // A takeover this connection cannot run: a stream takeover (gRPC) needs HTTP/2, so 505; one no protocol runs,
        // 500. Its route answers 505 itself in practice: this guards a takeover built elsewhere.
        Response response = handled instanceof Takeover takeover ? runnableHere(takeover) : handled;
        // One interface check for a plain response, the common case (a monomorphic call site folds it).
        boolean takesOver = response instanceof Takeover
                && (response instanceof Http1Takeover || response instanceof ConnectionUpgrade);

        // An upgrade drains the request body before taking the connection over. After a
        // failed body read (or a closed read channel) the byte stream position is unknown,
        // and a body longer than maxDrainSize is not worth reading: close the connection,
        // no upgrade head (CHAPPE-013, CHAPPE-021), gracefully while the channel is still
        // open (CHAPPE-014).
        if (takesOver
                && bodyStream != null
                && (bodyReadFailed(bodyStream) || !readChannel.isOpen() || !drained(bodyStream))) {
            lingerOnClose = readChannel.isOpen();
            return false;
        }
        // The upgraded connection reads through the read buffer: the drained body lets go of it first
        // (BUG-20261205-105).
        if (takesOver && !detachBody(BODY_DETACH_BOUND_NANOS)) {
            return false;
        }

        // 6a. A protocol module's upgrade (WebSocket): it writes its head and runs on the connection, then the HTTP
        // loop ends.
        if (response instanceof Http1Takeover takeover) {
            ended.countDown(); // taken over: a stopping server closes it, it does not wait for the application
            runTakeover(takeover);
            return false; // run() closes the connection (idempotent)
        }

        // 6b. Generic connection upgrade: write the application's head, then hand the
        // raw streams over and park until the application closes the connection.
        if (response instanceof ConnectionUpgrade upgrade) {
            ended.countDown(); // taken over: a stopping server closes it, it does not wait for the application
            runUpgrade(upgrade);
            return false; // run() closes the connection (idempotent)
        }

        // 6c. Write response. A head that cannot be written as is (a custom Response
        // bypassing the builder's checks) is refused before any byte: answer 500 and
        // close instead of a truncated or injected head (CHAPPE-008).
        try {
            writer.write(
                    response,
                    writeBuffer,
                    writeChannel,
                    keepAlive,
                    request.method(),
                    request.version(),
                    config.writeTimeout());
        } catch (InvalidResponseHeadException e) {
            // Also a body short of the length its head announces, before a byte of the response went out.
            // The message comes from the application's response: escaped and cut as any text it chose
            // (BUG-20261216-16).
            LOG.log(
                    System.Logger.Level.WARNING,
                    "Refusing an invalid response head: "
                            + LogText.escaped(e.getMessage(), HandlerFailureLog.MESSAGE_MAX));
            sendError(StatusCode.INTERNAL_SERVER_ERROR, "Internal Server Error");
            return false;
        }
        return true;
    }

    /**
     * {@code takeover} if this connection can run it, else the response that refuses it: a connection takeover, a
     * protocol's ({@link Http1Takeover}) or a {@link ConnectionUpgrade}, runs here. A takeover of HTTP/2 streams alone
     * ({@link Http2Takeover}, a gRPC call) gets {@code 505}, whoever built it (its route refuses HTTP/1.1 already;
     * this is the guardrail for a response built elsewhere). A takeover no protocol of the transport runs is
     * {@code 500}, logged, never written as the plain response it pretends to be.
     */
    private Response runnableHere(Takeover takeover) {
        if (takeover instanceof Http1Takeover || takeover instanceof ConnectionUpgrade) return takeover;
        if (takeover instanceof Http2Takeover) return Response.of(StatusCode.HTTP_VERSION_NOT_SUPPORTED);
        TakeoverRefusalLog.unrunnable(LOG, takeover.getClass(), request.path());
        return Response.of(StatusCode.INTERNAL_SERVER_ERROR);
    }

    /**
     * Step 6a: hands the connection over to a protocol module's takeover, on this thread. Every write is bounded by
     * {@code writeTimeout} (CHAPPE-055); the reads the protocol asks to be bounded are bounded by {@code readTimeout},
     * by a watchdog of their own (BUG-20261203-20): the connection's read side bounds a closing handshake
     * ({@link Http1Handover#boundNextRead()}), which another thread may start while a frame is being read.
     */
    private void runTakeover(Http1Takeover takeover) throws IOException {
        var handover = new Handover(TimedWriteChannel.of(writeChannel, watchdog, config.writeTimeout()));
        try {
            takeover.takeOver(handover);
        } finally {
            handover.stop();
        }
    }

    /** The connection as an {@link Http1Takeover} gets it. */
    private final class Handover implements Http1Handover {

        private final WritableByteChannel timedWriteChannel;
        /** The watchdog of the bounded reads, created at the first {@link #boundedReadChannel} call. */
        private ConnectionWatchdog frameWatchdog;

        Handover(WritableByteChannel timedWriteChannel) {
            this.timedWriteChannel = timedWriteChannel;
        }

        @Override
        public Request request() {
            return request;
        }

        @Override
        public ServerConfig config() {
            return config;
        }

        @Override
        public ReadableByteChannel readChannel() {
            return readChannel;
        }

        @Override
        public ReadableByteChannel boundedReadChannel(String what) {
            if (frameWatchdog == null) frameWatchdog = new ConnectionWatchdog(closeable);
            return TimedReadChannel.of(readChannel, frameWatchdog, config.readTimeout(), what);
        }

        @Override
        public ByteBuffer readBuffer() {
            return readBuffer;
        }

        @Override
        public WritableByteChannel writeChannel() {
            return timedWriteChannel;
        }

        @Override
        public Closeable closeable() {
            return closeable;
        }

        @Override
        public Closeable abortCloseable() {
            // An abort sends nothing: over TLS it closes the socket under the SslHandler, no close_notify (CHAPPE-060).
            return closeable instanceof SslHandler ssl ? ssl::abort : closeable;
        }

        @Override
        public void boundNextRead() {
            // After the server sent its Close frame, the peer has readTimeout to answer with its own: past it the
            // watchdog closes the connection and the read loop reports 1006 (CHAPPE-056). Runs at most once, as the
            // Close frame is sent once.
            long timeout = ConnectionWatchdog.nanos(config.readTimeout());
            if (timeout > 0) watchdog.armRead(timeout);
        }

        void stop() {
            if (frameWatchdog != null) frameWatchdog.stop();
        }
    }

    /**
     * Whether only the end of the connection can delimit the body of {@code response}: HTTP/1.0 has no chunked
     * encoding, so a body of unknown length to an HTTP/1.0 request that asked to keep its connection is sent with
     * {@code Connection: close} and ends it (RFC 9112 §6.3, BUG-20261210-72). So does a body the application sends
     * under a {@code Transfer-Encoding} of its own, in any version (BUG-20261211-20, BUG-20261211-56).
     */
    private boolean closeDelimits(Response response) {
        return (request.version() == HttpVersion.HTTP_1_0
                        && HttpResponseWriter.needsChunking(response, request.method()))
                || HttpResponseWriter.closeDelimitsAppCoding(response, request.method());
    }

    /**
     * Steps 7 to 9, once the response is written: whether the connection may read a next request.
     *
     * @return {@code false} when the connection must close, with {@link #lingerOnClose} set
     */
    private boolean afterResponse(RequestBodyInputStream bodyStream, boolean keepAlive) {
        // 7. A body read that failed (truncated, reset, an interrupt that closed the
        // channel) leaves the byte stream at an unknown position: never drain it nor parse
        // a next request from it, close the connection (CHAPPE-013). Close it gracefully
        // while the channel is still open (CHAPPE-014): the client may still be uploading,
        // and a close with its bytes unread would reset the connection and could destroy
        // the response it has not read yet. The lingering close only discards input.
        if (bodyStream != null && (bodyReadFailed(bodyStream) || !readChannel.isOpen())) {
            lingerOnClose = readChannel.isOpen();
            return false;
        }

        // 8. Drain the unread body (for keep-alive), within maxDrainSize. A drain that fails
        // (bad framing, a body cut short) is a failed body read too, and a body longer than
        // the budget is not worth reading (CHAPPE-021): same graceful close, no next request.
        if (bodyStream != null && !drained(bodyStream)) {
            lingerOnClose = readChannel.isOpen();
            return false;
        }

        // 9. Check keep-alive
        if (!keepAlive) {
            lingerOnClose = true;
            return false;
        }
        return true;
    }

    /**
     * Lingering close (RFC 9112 §9.6), see {@link LingeringClose}: plaintext
     * half-closes and drains the socket; TLS sends its close_notify first.
     */
    private void lingeringClose() {
        if (open) {
            if (readChannel instanceof SocketChannel sc) {
                LingeringClose.halfCloseAndDrain(sc, readBuffer);
            } else if (closeable instanceof SslHandler ssl) {
                ssl.closeNotifyAndDrain(readBuffer);
            }
        }
        close();
    }

    /**
     * Whether a handler failure comes from the request body cap: the exception, or one of its causes,
     * is a {@link RequestBodyTooLargeException}, or a read of this body threw one (CHAPPE-020).
     */
    private static boolean bodyTooLarge(Throwable failure, RequestBodyInputStream bodyStream) {
        if (bodyStream != null && bodyStream.failedTooLarge()) return true;
        return Causes.isA(failure, RequestBodyTooLargeException.class);
    }

    /** Whether reading the request body failed (a truncated or broken body leaves the stream unusable). */
    private static boolean bodyReadFailed(RequestBodyInputStream bodyStream) {
        return bodyStream.failed();
    }

    /**
     * Drains what the handler left of the request body, within {@code config.maxDrainSize()}
     * (CHAPPE-021), and with no read started once {@code readTimeout} has passed since now
     * (BUG-20261204-05): no handler waits for these bytes, and a bound on each read alone let a client
     * drip up to {@code maxDrainSize} bytes, one just under the timeout at a time. {@code false} when the
     * budget or the time ran out, or the read failed: the connection must then close instead of reading
     * a next request or switching protocols. A client that keeps sending has its last read return, and
     * the drain ends between two reads, leaving the connection open for its lingering close; only a read
     * that gets nothing for {@code readTimeout} is woken by the watchdog, which closes the connection.
     */
    private boolean drained(RequestBodyInputStream bodyStream) {
        if (drainChannel != null) bodyStream.readRestFrom(drainChannel.restart());
        try {
            return HttpBodyReader.drain(bodyStream, config.maxDrainSize());
        } catch (IOException _) {
            return false;
        }
    }

    /** {@link Body#release() Releases} the body of a response the handler returned; never throws. */
    private static void releaseBody(Response response) {
        try {
            Body body = response.body();
            if (body != null) body.release();
        } catch (RuntimeException _) {
            // best-effort: a release failure must not hide the exchange's outcome
        }
    }

    /**
     * The server stops (BUG-20261211-67): the request in progress, if any, is answered with {@code Connection: close}
     * and no request is read after it; a connection that waits for its next request closes now. A request whose first
     * bytes arrive just as it closes is not answered, as on any kept-alive connection the server closes: the client
     * may send it again. Any thread.
     */
    public void shutdownGracefully() {
        stopping = true;
        if (awaitingRequest) close();
    }

    /**
     * When this kept-alive connection began to wait for the first byte of its next request, on {@link
     * System#nanoTime()}, or {@code null} while it serves a request, and before it received its first: the server that
     * is at {@code maxConnections} closes the connection that has waited longest, and none that has not yet sent a
     * request, which its client is about to (BUG-20270102-05).
     */
    public Long idleSinceNanos() {
        return awaitingRequest && servedARequest ? idleSinceNanos : null;
    }

    /**
     * Closes the connection if it is kept alive and waits for its next request, and does nothing while it serves one.
     *
     * @return whether it waited, and was closed
     */
    public boolean closeIfIdle() {
        if (!awaitingRequest || !servedARequest) return false;
        close();
        return true;
    }

    /** Closes the connection. */
    public void close() {
        open = false;
        disarmDisconnectProbe();
        watchdog.stop();
        try {
            closeable.close();
        } catch (IOException _) {
            // Ignore
        }
    }

    // --- Client-disconnect probe (Request.onDisconnect) ---

    /** Sets the wait of the probe between two reads, for tests. */
    void probePeriod(Duration period) {
        this.probePeriod = period;
    }

    /** The thread of the probe armed last and not yet disarmed, for tests; {@code null} otherwise. */
    Thread probeThread() {
        return probeThread;
    }

    /**
     * Arms a best-effort client-disconnect probe for the request currently
     * being handled. Plaintext HTTP/1.1 only ({@code readChannel} must be the
     * raw {@link SocketChannel} so the probe can switch to non-blocking reads),
     * and only when the request body is absent — the probe reads into the
     * shared parse buffer, which would race a concurrent body consumer.
     */
    private boolean armDisconnectProbe(Runnable callback) {
        if (!(readChannel instanceof SocketChannel)) return false; // TLS / wrapped channel
        if (bodyPending || !open || probeArmed) return false;
        disconnectCallback = callback;
        probeArmed = true;
        probeThread = Thread.ofVirtual().name("chappe-disconnect-probe").start(this::probeLoop);
        return true;
    }

    /**
     * Polls the socket every 100 ms with a non-blocking, non-destructive read
     * into the parse buffer: EOF (FIN) or an IOException (RST) means the
     * client is gone → fire the callback. Pipelined bytes that arrive early
     * are simply kept in the buffer for the next parse iteration. The wait
     * between two reads ends as soon as the probe is disarmed (BUG-20261226-92).
     */
    private void probeLoop() {
        var sc = (SocketChannel) readChannel;
        try {
            while (probeArmed && open) {
                int n;
                sc.configureBlocking(false);
                try {
                    n = ReadBuffers.compactAndRead(readBuffer, sc);
                } finally {
                    sc.configureBlocking(true);
                }
                if (n == -1) {
                    fireDisconnect();
                    return;
                }
                if (!awaitNextProbe()) {
                    return;
                }
            }
        } catch (IOException _) {
            fireDisconnect(); // hard close / connection reset
        }
    }

    /**
     * Waits one probe period, or less: {@link #disarmDisconnectProbe()} unparks the probe, and a park may return
     * for no reason, so the caller reads {@link #probeArmed} again. Never an interrupt: one that lands in a channel
     * read closes the connection. The state is read just before the park because a lock of the channel, taken
     * between the two, may consume the permit of an unpark.
     *
     * @return whether the probe goes on
     */
    private boolean awaitNextProbe() {
        if (!probeArmed) {
            return false;
        }
        LockSupport.parkNanos(this, probePeriod.toNanos());
        // An interrupted thread does not park: stop rather than spin.
        return !Thread.currentThread().isInterrupted();
    }

    private void fireDisconnect() {
        if (!probeArmed) return;
        probeArmed = false;
        Runnable cb = disconnectCallback;
        disconnectCallback = null;
        if (cb != null) {
            try {
                cb.run();
            } catch (RuntimeException _) {
                // listener failure must not take the connection down
            }
        }
    }

    /** Stops the probe and waits for it to release the parse buffer/channel. */
    private void disarmDisconnectProbe() {
        probeArmed = false;
        disconnectCallback = null;
        Thread t = probeThread;
        probeThread = null;
        if (t != null) {
            LockSupport.unpark(t);
            try {
                t.join(500); // the unpark above ends the probe's wait
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            // Still running: it may read into the read buffer once more, so the connection reads no
            // next request, and its buffer never serves another connection (BUG-20261205-105).
            if (t.isAlive()) probeOutlived = true;
        }
    }

    // --- Generic connection upgrade ---

    /**
     * Takes the connection over for a {@link ConnectionUpgrade} (the request body is already
     * drained): writes the status line and the application's headers, then calls
     * {@link UpgradeHandler#onUpgrade} on this thread. Bytes already read past the request head
     * are copied out of the pooled {@code readBuffer} and are the first bytes of the upgraded
     * input.
     * <p>
     * The connection stays open after {@code onUpgrade} returns: this thread parks until
     * {@link UpgradedConnection#close()} is called (by the application, from any thread). An
     * exception from {@code onUpgrade}, or an interruption of the parked thread (server stop),
     * closes it. The idle timeout no longer applies once the connection is upgraded; end of
     * stream on the input does not close it either — the application decides. {@code writeTimeout}
     * still bounds each write of the output: a write the peer does not take within it closes the
     * connection (BUG-20261225-61).
     */
    private void runUpgrade(ConnectionUpgrade upgrade) throws IOException {
        writer.writeUpgradeHead(upgrade.status(), upgrade.headers(), writeBuffer, writeChannel, config.writeTimeout());
        var timed = TimedWriteChannel.of(writeChannel, watchdog, config.writeTimeout());
        try (var conn =
                new UpgradedConnectionImpl(readChannel, timed, readBuffer, closeable, request, watchdog::writeFired)) {
            serveUpgraded(upgrade.handler(), conn);
        }
    }

    /**
     * Runs the upgrade handler and parks until the connection is closed; a handler failure or an
     * interruption returns at once, and the caller closes the connection. The failure is logged as
     * any handler's: one escaped line, rationed, the stack trace at DEBUG (BUG-20261216-16).
     */
    private static void serveUpgraded(UpgradeHandler handler, UpgradedConnectionImpl conn) {
        try {
            handler.onUpgrade(conn);
            conn.awaitClose();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Request upgraded = conn.request();
            HandlerFailureLog.log(LOG, "upgrade handler", upgraded.method(), upgraded.path(), e, "connection closed");
        }
    }

    // --- Internal helpers ---

    /**
     * Waits for the first byte of the next request, bounded by
     * {@code config.idleTimeout()}.
     *
     * <p>Bytes already buffered (pipelining) are served first. Otherwise one
     * blocking read, bounded by the connection's {@link ConnectionWatchdog}:
     * it closes the connection at the deadline, which wakes the read
     * ({@code AsynchronousCloseException}) — the Loom-friendly way to bound a
     * blocking read; {@code Selector.select} would pin the carrier thread and
     * {@code SO_TIMEOUT} does not apply to channel reads.</p>
     *
     * <p>No non-blocking probe read comes first: a blocking read on a virtual
     * thread already tries the socket without blocking before it parks, so a
     * probe only added a read and two switches of the blocking mode per
     * request. The probe paid off when every bounded wait started its own
     * watchdog thread; arming the per-connection watchdog is a field write
     * and a compare-and-set.</p>
     *
     * <p>Over TLS the read goes through the {@link SslHandler}, which the
     * watchdog closes at the deadline: it unwraps the bytes it already holds
     * before it touches the socket, and returns once a whole record is
     * decrypted. The first request after the handshake waits here too: the
     * server no longer reads it before the connection starts
     * (BUG-20261203-24).</p>
     *
     * @return {@code true} when request bytes are available; {@code false} on
     *         EOF, idle timeout or interruption (caller closes the connection)
     */
    private boolean awaitNextRequest() {
        if (readBuffer.hasRemaining()) return true; // pipelined bytes
        idleSinceNanos = System.nanoTime();
        awaitingRequest = true;
        readBuffer.compact();
        try {
            // Set, then checked: shutdownGracefully() sets stopping, then checks awaitingRequest. One of the two
            // sees the other, so a connection that waits for a request when the server stops always closes.
            return !stopping && readBoundedByIdleTimeout();
        } finally {
            awaitingRequest = false;
            readBuffer.flip(); // a failed read leaves the buffer in read mode (CHAPPE-013)
        }
    }

    /** One blocking read of the next request's first bytes, bounded by {@link #idleTimeoutNanos}. */
    private boolean readBoundedByIdleTimeout() {
        ConnectionWatchdog.Deadline deadline = watchdog.armRead(idleTimeoutNanos);
        if (deadline == null) return false; // the watchdog already closed the connection
        int n;
        try {
            n = readChannel.read(readBuffer);
        } catch (IOException _) {
            watchdog.disarmRead(deadline);
            return false; // closed by the watchdog (idle timeout) or connection lost
        }
        return watchdog.disarmRead(deadline) && n > 0;
    }

    /**
     * Sets up the request body.
     *
     * <p>Framing must never be ambiguous (RFC 9112 §6.3, anti request-smuggling): a request with
     * both {@code Transfer-Encoding} and {@code Content-Length}, a {@code Transfer-Encoding}
     * whose final coding is not {@code chunked}, or more than one or a non-canonical
     * {@code Content-Length} value is rejected with 400 and the connection is closed, so a front
     * proxy and chappe can never disagree on where the body ends.</p>
     *
     * @return the body InputStream, or null if there is no body
     * @throws BadBodyException if the framing is invalid or the body exceeds the limit
     */
    private RequestBodyInputStream setupBody() throws BadBodyException {
        var headers = request.headers();
        var transferEncodings = headers.all("Transfer-Encoding");
        var contentLengths = headers.all("Content-Length");

        if (!transferEncodings.isEmpty()) {
            if (!contentLengths.isEmpty()) {
                throw new BadBodyException("Transfer-Encoding and Content-Length are mutually exclusive");
            }
            return chunkedRequestBody(transferEncodings);
        }

        if (!contentLengths.isEmpty()) {
            long cl = parseContentLength(contentLengths);
            if (cl == 0) return null;
            if (cl > config.maxRequestSize()) {
                // RFC 9110 §15.5.14: the body is refused for its size, not for its framing.
                throw new BadBodyException(
                        StatusCode.PAYLOAD_TOO_LARGE,
                        "Content-Length " + cl + " exceeds max " + config.maxRequestSize());
            }
            restartBodyProgress();
            return HttpBodyReader.fixedLength(readBuffer, bodyChannel, cl);
        }

        return null;
    }

    /** A request body starts: its reads get the whole {@code readTimeout} to bring {@link #MIN_BODY_PROGRESS_BYTES}. */
    private void restartBodyProgress() {
        if (bodyProgress != null) bodyProgress.restart();
    }

    /**
     * Validates the Transfer-Encoding codings (RFC 9112 §6.3) and returns the chunked body reader.
     *
     * @throws BadBodyException if the request is not HTTP/1.1, carries more than one
     *         {@code Transfer-Encoding} field or an empty coding, the final coding is not
     *         {@code chunked}, or a preceding coding is unsupported
     */
    private RequestBodyInputStream chunkedRequestBody(List<String> transferEncodings) throws BadBodyException {
        if (request.version() != HttpVersion.HTTP_1_1) {
            throw new BadBodyException("Transfer-Encoding requires HTTP/1.1");
        }
        if (transferEncodings.size() > 1) {
            // RFC 9110 §5.3 lets a recipient join the lines; a front proxy may read the first alone instead, and
            // an empty line was skipped here (BUG-20261205-104). No client sends two.
            throw new BadBodyException("more than one Transfer-Encoding field");
        }
        var codings = transferCodings(transferEncodings.get(0));
        if (!"chunked".equals(codings.get(codings.size() - 1))) {
            throw new BadBodyException("the final Transfer-Encoding coding must be 'chunked'");
        }
        if (codings.size() > 1) {
            // RFC 9112 §6.1: Chappe decodes no transfer coding but chunked, and an unsupported one is a 501, never
            // skipped. "identity" is no transfer coding any more (RFC 9112 removed it): a front proxy may refuse it
            // or frame the body another way, so it is refused too (BUG-20261205-104).
            throw new BadBodyException(StatusCode.NOT_IMPLEMENTED, "unsupported transfer coding: " + codings.get(0));
        }
        restartBodyProgress();
        return HttpBodyReader.chunked(
                readBuffer,
                bodyChannel,
                framingChannel,
                request::setTrailers,
                config.maxRequestSize(),
                config.maxHeaderSize());
    }

    /**
     * Splits a comma-separated list header value without regex (a literal ',' split keeps the
     * empty elements; the callers decide to ignore or reject them, RFC 9110 §5.6.1).
     */
    private static List<String> splitListItems(String value) {
        var items = new ArrayList<String>();
        int start = 0;
        for (int i = value.indexOf(','); i >= 0; i = value.indexOf(',', start)) {
            items.add(value.substring(start, i));
            start = i + 1;
        }
        items.add(value.substring(start));
        return items;
    }

    /**
     * Splits a Transfer-Encoding value into its codings, lower-cased, without the OWS around them: SP and HTAB alone,
     * where {@code String.trim()} also dropped NUL, VT, FF and the other control bytes. An empty value or element is
     * refused, never skipped: {@code ,chunked} or {@code chunked ,} is a list a front proxy may read otherwise
     * (BUG-20261205-104).
     *
     * @return the codings, never empty
     */
    private static List<String> transferCodings(String transferEncoding) throws BadBodyException {
        var codings = new ArrayList<String>();
        for (var token : splitListItems(transferEncoding)) {
            var coding = trimOws(token).toLowerCase(Locale.ROOT);
            if (coding.isEmpty()) throw new BadBodyException("empty Transfer-Encoding coding");
            codings.add(coding);
        }
        return codings;
    }

    /**
     * Parses the Content-Length header (RFC 9112 §6.3): one line holding one value, canonical — digits only, no
     * sign, no leading zero — so every intermediary parses the same length. Several values, even identical ones
     * ({@code 5, 5}, or two lines of {@code 5}), are refused: RFC 9112 lets a recipient read them as one, but a front
     * proxy that reads them as invalid and frames the request its own way disagrees on the length, and the
     * application read the list as the field (BUG-20261209-121).
     */
    private static long parseContentLength(List<String> contentLengths) throws BadBodyException {
        if (contentLengths.size() > 1) {
            throw new BadBodyException("more than one Content-Length field");
        }
        var value = contentLengths.getFirst();
        if (value.indexOf(',') >= 0) {
            throw new BadBodyException("Content-Length lists more than one value");
        }
        var t = trimOws(value);
        if (!isCanonicalNonNegativeLong(t)) {
            throw new BadBodyException("Invalid Content-Length: " + t);
        }
        try {
            return Long.parseLong(t);
        } catch (NumberFormatException _) {
            throw new BadBodyException("Content-Length out of range: " + t);
        }
    }

    /**
     * {@code s} without the SP and HTAB around it (OWS, RFC 9110 §5.6.3): any other byte stays, so a value that
     * holds a control byte fails its own check instead of being read as the bytes it surrounds (BUG-20261205-104).
     */
    private static String trimOws(String s) {
        int from = 0;
        int end = s.length();
        while (from < end && ChunkSizeLine.isBws(s.charAt(from))) from++;
        while (end > from && ChunkSizeLine.isBws(s.charAt(end - 1))) end--;
        return s.substring(from, end);
    }

    /** Canonical decimal form of a non-negative long: digits only, no leading zero unless "0". */
    private static boolean isCanonicalNonNegativeLong(String t) {
        if (t.isEmpty() || t.length() > 19) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return t.equals("0") || t.charAt(0) != '0';
    }

    private static final class BadBodyException extends Exception {
        private final transient StatusCode status;

        BadBodyException(String message) {
            this(StatusCode.BAD_REQUEST, message);
        }

        BadBodyException(StatusCode status, String message) {
            super(message);
            this.status = status;
        }

        StatusCode status() {
            return status;
        }
    }

    private long contentLength() {
        var headers = request.headers();
        var transferEncoding = headers.firstOrNull("Transfer-Encoding");
        if ("chunked".equalsIgnoreCase(transferEncoding)) return -1;

        return headers.first("Content-Length")
                .map(s -> {
                    try {
                        return Long.parseLong(s);
                    } catch (NumberFormatException _) {
                        return -1L;
                    }
                })
                .orElse(-1L);
    }

    /**
     * Whether the connection may serve a next request (RFC 9112 §9.3): over HTTP/1.1 unless {@code close} is among the
     * options of {@code Connection}, over HTTP/1.0 only when {@code keep-alive} is and {@code close} is not. The field
     * is a list of tokens, on one line or several (RFC 9110 §7.6.1): the first line compared as a whole kept the
     * connection of {@code Connection: close, TE} (BUG-20261209-122).
     */
    private boolean isKeepAlive() {
        if (connectionHasOption("close")) return false;
        return request.version() == HttpVersion.HTTP_1_1 || connectionHasOption("keep-alive");
    }

    /** Whether an element of a {@code Connection} line of the request is {@code option}, ignoring case and OWS. */
    private boolean connectionHasOption(String option) {
        for (int i = 0; i < request.headerCount(); i++) {
            if ("Connection".equalsIgnoreCase(request.headerName(i)) && listHolds(request.headerValue(i), option)) {
                return true;
            }
        }
        return false;
    }

    /** Whether an element of the comma-separated list {@code value} is {@code token}, ignoring case and OWS. */
    private static boolean listHolds(String value, String token) {
        int start = 0;
        while (start <= value.length()) {
            int comma = value.indexOf(',', start);
            int end = comma < 0 ? value.length() : comma;
            int from = start;
            while (from < end && ChunkSizeLine.isBws(value.charAt(from))) from++;
            while (end > from && ChunkSizeLine.isBws(value.charAt(end - 1))) end--;
            if ((end - from) == token.length() && value.regionMatches(true, from, token, 0, token.length()))
                return true;
            if (comma < 0) return false;
            start = comma + 1;
        }
        return false;
    }

    private void sendError(StatusCode status, String message) {
        lingerOnClose = true;
        try {
            writer.writeError(status, message, writeBuffer, writeChannel, config.writeTimeout());
        } catch (IOException _) {
            // Connection already lost
        }
    }
}
