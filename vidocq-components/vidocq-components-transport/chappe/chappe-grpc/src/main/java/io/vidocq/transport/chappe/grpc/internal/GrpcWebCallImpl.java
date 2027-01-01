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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.RequestBodyTooLargeException;
import io.vidocq.transport.chappe.api.internal.HeaderFields;
import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.http.HttpRequestImpl;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2Stream;

/**
 * {@link GrpcCall} variant for gRPC-Web (PROTOCOL-WEB.md) backed by an HTTP/2 stream.
 * <p>
 * Differences compared to {@link GrpcCallImpl}:
 * <ul>
 *   <li>negotiated content type: {@code application/grpc-web} or {@code application/grpc-web-text}</li>
 *   <li>"trailers" are emitted as a special DATA frame ({@code 0x80} prefix via
 *       {@link GrpcWebFraming#encodeTrailerFrame(Headers)}), not as a separate
 *       HEADERS frame — browsers do not read HTTP/2 trailers</li>
 *   <li>{@link GrpcWebDispatch.Mode#TEXT} mode: the entire request/response body is
 *       Base64-encoded (chunk by chunk)</li>
 * </ul>
 * <p>
 * The {@code grpc-timeout} parser and {@code grpc-encoding} negotiation are
 * reused from {@link GrpcCallImpl} (public static methods).
 */
public final class GrpcWebCallImpl implements GrpcCall {

    private final Http2Stream stream;
    private final HttpRequestImpl request;
    private final Http2Connection connection;
    private final GrpcWebDispatch.Mode mode;
    private final GrpcInflation inflation;
    private final GrpcFrameReader frameReader;
    private final InputStream bodyStream;
    private final String contentType;
    private final long deadlineNanoTime;
    private final boolean requestEncodingUnsupported;
    private final boolean requestBodyTooLarge;
    private final long bodyLimit;
    /** Why the text body was refused for the budgets, {@code null} when it was not (BUG-20270101-103). */
    private final String budgetRefusal;

    private final Headers.Builder responseHeadersBuilder = Headers.builder();
    private final Headers.Builder responseTrailersBuilder = Headers.builder();
    /**
     * Guards the response state: both builders, {@code initialHeadersSent} and {@code responseEncoding}. A
     * change of the initial headers made while {@code send} writes them waits for the write, then is refused:
     * it can no longer be dropped between the moment the headers are built and the moment they are marked sent
     * (CHAPPE-039).
     */
    private final Object writeLock = new Object();

    final AtomicBoolean completed = new AtomicBoolean(false);
    private boolean initialHeadersSent;
    private String responseEncoding;

    public GrpcWebCallImpl(
            Http2Stream stream, HttpRequestImpl request, Http2Connection connection, GrpcWebDispatch.Mode mode)
            throws IOException {
        this.stream = stream;
        this.request = request;
        this.connection = connection;
        this.mode = mode;
        var ct = request.headers().firstOrNull("content-type");
        this.contentType = (ct != null) ? ct : defaultContentType(mode);

        long deadlineNs = -1L;
        var timeoutHeader = request.headers().firstOrNull("grpc-timeout");
        if (timeoutHeader != null) {
            long nanos = GrpcCallImpl.parseTimeoutNanos(timeoutHeader);
            if (nanos > 0) deadlineNs = System.nanoTime() + nanos;
        }
        this.deadlineNanoTime = deadlineNs;

        // Inbound grpc-encoding negotiation (same logic as GrpcCallImpl).
        var clientEncoding = request.headers().firstOrNull(GrpcCallRunner.GRPC_ENCODING);
        this.requestEncodingUnsupported = GrpcCallImpl.unsupportedEncoding(clientEncoding);
        this.inflation = GrpcCallImpl.inflation(connection, request.remoteAddress());
        // A binary body is read message by message, each charged and bound while it arrives; a text body is read whole
        // below, charged as it is read.
        this.frameReader = GrpcCallImpl.frameReader(
                clientEncoding,
                inflation,
                mode == GrpcWebDispatch.Mode.TEXT
                        ? null
                        : new GrpcReceiveGuard(
                                inflation.budget(), stream, connection.config().readTimeout()));

        // TEXT mode body: read all then Base64-decode. V1 assumes a single
        // unary call (or short client-streaming). Chunk-by-chunk streaming is
        // possible for BINARY; in TEXT mode browser clients usually send a single
        // full chunk (full XHR POST).
        // The text body stays under maxRequestSize and readTimeout (CHAPPE-025): a body over the cap
        // ends the call with RESOURCE_EXHAUSTED, without running the handler.
        if (mode == GrpcWebDispatch.Mode.TEXT) {
            byte[] raw;
            long tooLargeLimit = -1;
            String refusal = null;
            try {
                raw = readCharged(stream.createBody().asInputStream(), inflation);
            } catch (RequestBodyTooLargeException e) {
                raw = new byte[0];
                tooLargeLimit = e.limit();
            } catch (GrpcMessageTooLargeException e) {
                raw = new byte[0];
                refusal = e.getMessage();
            }
            this.requestBodyTooLarge = tooLargeLimit >= 0;
            this.bodyLimit = tooLargeLimit;
            this.budgetRefusal = refusal;
            if (refusal != null || tooLargeLimit >= 0)
                inflation.end(); // the handler never runs: what was read goes back
            this.bodyStream = decodedText(raw);
        } else {
            this.requestBodyTooLarge = false;
            this.bodyLimit = -1;
            this.budgetRefusal = null;
            this.bodyStream = stream.createBody().asInputStream();
        }
    }

    /**
     * Reads the whole body of a text-mode call, charging each chunk to the budgets of the connection and of the
     * server, which {@code inflation} gives back when the call ends: the bodies of many concurrent calls no longer add
     * up past them (BUG-20270101-103).
     *
     * @throws GrpcMessageTooLargeException if the body does not fit in what is left of them
     */
    private static byte[] readCharged(InputStream body, GrpcInflation inflation) throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[CHARGE_CHUNK];
        int read;
        while ((read = body.read(chunk)) != -1) {
            inflation.chargeBody(read);
            out.write(chunk, 0, read);
        }
        return out.toByteArray();
    }

    /** The bytes of a text body read, and charged, at a time. */
    private static final int CHARGE_CHUNK = 16 * 1024;

    /**
     * The messages of a text-mode body, decoded from base64. A body that is not base64 used to throw {@link
     * IllegalArgumentException} out of the constructor, which reset the stream: it now reads as a framing error, so
     * the call ends {@code INTERNAL} with a message that says why, at every read (BUG-20261210-76).
     */
    private static InputStream decodedText(byte[] raw) {
        if (raw.length == 0) return new ByteArrayInputStream(raw);
        try {
            return new ByteArrayInputStream(GrpcWebFraming.base64Decode(raw));
        } catch (IllegalArgumentException e) {
            String why = "gRPC-Web text body is not valid base64: " + e.getMessage();
            return new InputStream() {
                @Override
                public int read() throws IOException {
                    throw new GrpcFrameException(why);
                }

                // As InputStream.read(byte[], int, int): no byte asked, none read; otherwise the refusal.
                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    Objects.checkFromIndexSize(off, len, b.length);
                    if (len == 0) return 0;
                    throw new GrpcFrameException(why);
                }
            };
        }
    }

    @Override
    public byte[] receive() throws IOException {
        return GrpcCallRunner.receive(this, inflation, frameReader, bodyStream);
    }

    @Override
    public void send(byte[] message) throws IOException {
        synchronized (writeLock) {
            if (completed.get()) throw new IllegalStateException("call already completed");
            ensureInitialHeadersSent();
            boolean compressed = false;
            byte[] payload = message;
            if ("gzip".equals(responseEncoding)) {
                payload = GrpcCallImpl.gzip(message);
                compressed = true;
            }
            byte[] framed = GrpcFrameWriter.encode(payload, compressed);
            byte[] toWire = (mode == GrpcWebDispatch.Mode.TEXT) ? GrpcWebFraming.base64Encode(framed) : framed;
            connection.sendDataChunked(stream, toWire, 0, toWire.length, false);
        }
    }

    @Override
    public void complete(int grpcStatus, String message) throws IOException {
        synchronized (writeLock) {
            if (!completed.compareAndSet(false, true)) return;
            GrpcCallRunner.completing(inflation, stream);

            responseTrailersBuilder.add("grpc-status", Integer.toString(grpcStatus));
            if (message != null && !message.isEmpty()) {
                responseTrailersBuilder.add("grpc-message", encodePercent(message));
            }

            // gRPC-Web: no trailers-only HEADERS frame. Even on immediate error,
            // emit :status 200 + content-type, then a DATA frame
            // containing ONLY the trailer frame (0x80 prefix).
            ensureInitialHeadersSent();
            byte[] trailerFrame = GrpcWebFraming.encodeTrailerFrame(responseTrailersBuilder.build());
            byte[] toWire =
                    (mode == GrpcWebDispatch.Mode.TEXT) ? GrpcWebFraming.base64Encode(trailerFrame) : trailerFrame;
            connection.sendDataChunked(stream, toWire, 0, toWire.length, true);
            stream.halfCloseLocal();
        }
    }

    @Override
    public Headers metadata() {
        return request.headers();
    }

    @Override
    public void addHeader(String name, String value) {
        synchronized (writeLock) {
            if (initialHeadersSent) {
                throw new IllegalStateException("initial headers already sent");
            }
            HeaderFields.requireValid("header", name, value); // CHAPPE-008
            responseHeadersBuilder.add(name, value);
        }
    }

    @Override
    public void addTrailer(String name, String value) {
        synchronized (writeLock) {
            if (completed.get()) {
                throw new IllegalStateException("call already completed");
            }
            HeaderFields.requireValid("trailer", name, value); // CHAPPE-008
            responseTrailersBuilder.add(name, value);
        }
    }

    @Override
    public boolean isCancelled() {
        return stream.isCancelled();
    }

    @Override
    public String contentType() {
        return contentType;
    }

    @Override
    public Optional<Duration> deadline() {
        if (deadlineNanoTime < 0) return Optional.empty();
        long remaining = deadlineNanoTime - System.nanoTime();
        return Optional.of(remaining > 0 ? Duration.ofNanos(remaining) : Duration.ZERO);
    }

    @Override
    public void useResponseEncoding(String encoding) {
        synchronized (writeLock) {
            if (initialHeadersSent) {
                throw new IllegalStateException("initial headers already sent");
            }
            if (encoding == null || "identity".equalsIgnoreCase(encoding)) {
                this.responseEncoding = null;
                return;
            }
            if ("gzip".equalsIgnoreCase(encoding)) {
                this.responseEncoding = "gzip";
                return;
            }
            throw new UnsupportedOperationException("unsupported gRPC encoding: " + encoding);
        }
    }

    /** Initial headers: :status 200 + gRPC-Web content-type + grpc-accept-encoding (+ grpc-encoding if configured). */
    private void ensureInitialHeadersSent() throws IOException {
        if (initialHeadersSent) return;
        String responseContentType =
                (mode == GrpcWebDispatch.Mode.TEXT) ? "application/grpc-web-text" : "application/grpc-web";
        var builder = Headers.builder()
                .add("content-type", responseContentType)
                .add("grpc-accept-encoding", GrpcCallRunner.SERVER_ACCEPT_ENCODING);
        if (responseEncoding != null) {
            builder.add(GrpcCallRunner.GRPC_ENCODING, responseEncoding);
        }
        for (var entry : responseHeadersBuilder.build()) {
            builder.add(entry.name(), entry.value());
        }
        connection.writeResponseHeaders(stream, 200, builder.build(), false);
        initialHeadersSent = true;
    }

    /** Same as {@code GrpcCallImpl.encodePercent} — minor duplication rather than cross-class coupling. */
    private static String encodePercent(String s) {
        var bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var sb = new StringBuilder(bytes.length);
        for (byte b : bytes) {
            int u = b & 0xFF;
            if (u >= 0x20 && u <= 0x7E && u != '%') {
                sb.append((char) u);
            } else {
                sb.append('%');
                sb.append(Character.forDigit((u >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(u & 0xF, 16));
            }
        }
        return sb.toString();
    }

    /**
     * Handler execution loop with error handling (parallel to
     * {@link GrpcCallImpl#run}). Handles unknown request codec (→ immediate
     * UNIMPLEMENTED) and deadline ({@code grpc-timeout}) through a watchdog virtual thread.
     */
    public static void run(GrpcWebCallImpl call, io.vidocq.transport.chappe.grpc.GrpcHandler handler) {
        if (call.budgetRefusal != null) {
            GrpcCallRunner.completeQuietly(call, GrpcStatus.RESOURCE_EXHAUSTED, call.budgetRefusal);
            return;
        }
        if (call.requestBodyTooLarge) {
            GrpcCallRunner.completeQuietly(
                    call,
                    GrpcStatus.RESOURCE_EXHAUSTED,
                    "request body exceeds the limit of " + call.bodyLimit + " bytes");
            return;
        }
        if (call.requestEncodingUnsupported) {
            String clientEnc = call.request.headers().firstOrNull(GrpcCallRunner.GRPC_ENCODING);
            GrpcCallRunner.completeQuietly(
                    call, GrpcStatus.UNIMPLEMENTED, GrpcCallRunner.unsupportedEncodingMessage(clientEnc));
            call.inflation.end(); // the handler never runs: what the text body was charged goes back
            return;
        }
        GrpcCallRunner.run(
                call,
                call.completed,
                call.stream,
                call.deadlineNanoTime,
                "chappe-grpcweb-deadline-",
                handler,
                call.inflation);
    }

    /** The content type of a request that sent none: that of its gRPC-Web mode. */
    private static String defaultContentType(GrpcWebDispatch.Mode mode) {
        return mode == GrpcWebDispatch.Mode.TEXT ? "application/grpc-web-text" : "application/grpc-web";
    }
}
