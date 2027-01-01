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
import java.io.OutputStream;
import java.io.Serial;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.internal.HeaderFields;
import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcStatus;

/**
 * {@link GrpcCall} implementation backed by a standard HTTP/1.1 body (buffered for
 * reading, streaming for writing via {@link OutputStream}).
 * <p>
 * Used by {@link GrpcRoute} when the request arrives over HTTP/1.1
 * (the typical browser client without HTTP/2 or JDK {@code HttpClient} in cleartext).
 * Over HTTP/2, it switches instead to {@code GrpcWebCallImpl} (streaming via DATA frames)
 * through the {@link GrpcWebDispatch} marker.
 *
 * <p>Practical differences vs HTTP/2:
 * <ul>
 *   <li><b>Reading</b>: the entire request body is read upfront in the constructor, so
 *       {@code receive()} parses from an in-memory buffer — no I/O blocking</li>
 *   <li><b>Writing</b>: each {@code send}/{@code complete} writes immediately to the
 *       HTTP/1.1 response's chunked-encoding {@link OutputStream}</li>
 * </ul>
 *
 * <p>Package-private: internal use by {@link GrpcRoute} only.
 */
final class GrpcWebBufferedCall implements GrpcCall {

    private static final byte TRAILER_FLAG = (byte) 0x80;
    private static final String SERVER_ACCEPT_ENCODING = "identity, gzip";

    /**
     * The receive limit of one message, 4 MiB: the default of gRPC, and the limit of {@code GrpcFrameReader} over
     * HTTP/2 (a local copy, as the other framing helpers below).
     */
    static final int MAX_MESSAGE_SIZE = 4 * 1024 * 1024;

    private final Request request;
    private final OutputStream out;
    private final GrpcWebDispatch.Mode mode;
    private final ByteArrayInputStream bodyStream;
    private final String contentType;

    /** Why the body cannot be read, once a read failed or the text body is not base64. */
    private String frameFailure;

    private final long deadlineNanoTime;

    private final Headers.Builder responseTrailersBuilder = Headers.builder();
    private boolean completed;
    private boolean initialEmissionDone;
    /** The call's deadline passed: {@link #isCancelled()}; set by the watchdog, another thread than the handler's. */
    private volatile boolean cancelled;

    GrpcWebBufferedCall(Request request, OutputStream out, GrpcWebDispatch.Mode mode) throws IOException {
        this.request = request;
        this.out = out;
        this.mode = mode;

        var ct = request.headers().firstOrNull("content-type");
        this.contentType = ct != null ? ct : defaultContentType(mode);

        long deadlineNs = -1L;
        var timeoutHeader = request.headers().firstOrNull("grpc-timeout");
        if (timeoutHeader != null) {
            long nanos = parseTimeoutNanos(timeoutHeader);
            if (nanos > 0) deadlineNs = System.nanoTime() + nanos;
        }
        this.deadlineNanoTime = deadlineNs;

        // Read entire body (browser POST: everything arrives at once).
        byte[] raw = request.body() != null ? request.body().asInputStream().readAllBytes() : new byte[0];
        byte[] decoded = raw;
        if (mode == GrpcWebDispatch.Mode.TEXT && raw.length > 0) {
            try {
                decoded = Base64.getDecoder().decode(raw);
            } catch (IllegalArgumentException e) {
                // Not base64: every read fails, and the call ends INTERNAL saying why (BUG-20261210-76).
                frameFailure = "gRPC-Web text body is not valid base64: " + e.getMessage();
                decoded = new byte[0];
            }
        }
        this.bodyStream = new ByteArrayInputStream(decoded);
    }

    /** The content type of the mode, used when the request carries none. */
    static String defaultContentType(GrpcWebDispatch.Mode mode) {
        return mode == GrpcWebDispatch.Mode.TEXT ? "application/grpc-web-text" : "application/grpc-web";
    }

    /**
     * The next message. Once a read failed, every later one fails with the same message: what is left of the body is
     * not a sequence of frames, and a read past a refused prefix would take the next bytes for one (BUG-20261210-76).
     * A message past {@link #MAX_MESSAGE_SIZE} ends the call {@code RESOURCE_EXHAUSTED} before the handler sees the
     * exception, as over HTTP/2, so that whatever the handler does with it, the status stands (BUG-20261210-95).
     */
    @Override
    public byte[] receive() throws IOException {
        if (frameFailure != null) throw new FrameException(frameFailure);
        try {
            return readFrame();
        } catch (MessageTooLargeException e) {
            frameFailure = e.getMessage();
            completeQuietly(GrpcStatus.RESOURCE_EXHAUSTED, e.getMessage());
            throw e;
        } catch (FrameException e) {
            frameFailure = e.getMessage();
            throw e;
        }
    }

    /** Completes the call; a lost connection leaves nothing to report it to. */
    private void completeQuietly(int status, String message) {
        try {
            complete(status, message);
        } catch (IOException _) {
            // lost connection: nothing more can reach the client
        }
    }

    private byte[] readFrame() throws IOException {
        int b0 = bodyStream.read();
        if (b0 == -1)
            return null; // NOSONAR java:S1168 - null ends the body, as in GrpcCall#receive; an empty array is a message
        int compressed = b0 & 0xFF;
        if (compressed != 0) {
            // Buffered V1: inbound compression not implemented (H1 is only a fallback
            // for browsers, which almost never send gzip payloads).
            throw new FrameException("compressed inbound message not supported in HTTP/1.1 gRPC-Web fallback");
        }
        int b1 = bodyStream.read();
        int b2 = bodyStream.read();
        int b3 = bodyStream.read();
        int b4 = bodyStream.read();
        if ((b1 | b2 | b3 | b4) < 0) throw new FrameException("truncated gRPC frame header");
        long len = ((long) (b1 & 0xFF) << 24) | ((b2 & 0xFF) << 16) | ((b3 & 0xFF) << 8) | (b4 & 0xFF);
        // The receive limit of gRPC holds here as over HTTP/2, checked on the declared length first (BUG-20261210-95).
        if (len > MAX_MESSAGE_SIZE) throw new MessageTooLargeException();
        // The body is in memory: a length past what it holds is a truncated frame, whatever its value. One of 2^31 or
        // more was read as a negative int, and readNBytes threw IllegalArgumentException (BUG-20261210-75).
        if (len > bodyStream.available()) throw new FrameException("truncated gRPC payload");
        return bodyStream.readNBytes((int) len);
    }

    /**
     * A request this call cannot read. Its message, written by Chappe, is the status message the client gets when the
     * handler lets it through; any other exception of a handler is answered with a fixed message (BUG-20261210-3).
     */
    static class FrameException extends IOException {

        @Serial
        private static final long serialVersionUID = 1L;

        FrameException(String message) {
            super(message);
        }
    }

    /** A message whose declared length is past {@link #MAX_MESSAGE_SIZE}: the call ends {@code RESOURCE_EXHAUSTED}. */
    static final class MessageTooLargeException extends FrameException {

        @Serial
        private static final long serialVersionUID = 1L;

        MessageTooLargeException() {
            super("gRPC message exceeds the max size of " + MAX_MESSAGE_SIZE + " bytes");
        }
    }

    @Override
    public synchronized void send(byte[] message) throws IOException {
        if (completed) throw new IllegalStateException("call already completed");
        byte[] framed = encodeMessageFrame(message);
        writeChunk(framed);
    }

    @Override
    public synchronized void complete(int grpcStatus, String message) throws IOException {
        if (completed) return;
        completed = true;

        responseTrailersBuilder.add("grpc-status", Integer.toString(grpcStatus));
        if (message != null && !message.isEmpty()) {
            responseTrailersBuilder.add("grpc-message", encodePercent(message));
        }
        byte[] trailerFrame = encodeTrailerFrame(responseTrailersBuilder.build());
        writeChunk(trailerFrame);
        out.flush();
    }

    private void writeChunk(byte[] frame) throws IOException {
        if (mode == GrpcWebDispatch.Mode.TEXT) {
            out.write(Base64.getEncoder().encode(frame));
        } else {
            out.write(frame);
        }
        initialEmissionDone = true;
    }

    @Override
    public Headers metadata() {
        return request.headers();
    }

    @Override
    public void addHeader(String name, String value) {
        // The router emits the initial headers through the Response builder, and this buffered
        // HTTP/1.1 fallback cannot add one once the response is open.
        if (initialEmissionDone) {
            throw new IllegalStateException("initial response already emitted");
        }
        // Before that, nothing to do either: the router fixed the response headers before the
        // handler ran.
    }

    @Override
    public synchronized void addTrailer(String name, String value) {
        if (completed) {
            throw new IllegalStateException("call already completed");
        }
        HeaderFields.requireValid("trailer", name, value); // serialized as a header line (CHAPPE-008)
        responseTrailersBuilder.add(name, value);
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    /**
     * The deadline of the call passed (BUG-20270101-104): the call is cancelled, ends with {@code DEADLINE_EXCEEDED}
     * unless the handler completed it, and its response body ends, so that a handler that waits without sending no
     * longer holds the response open. Called by the watchdog of the call, from its own thread.
     */
    synchronized void expire() {
        cancelled = true;
        if (completed) return;
        completeQuietly(GrpcStatus.DEADLINE_EXCEEDED, "deadline exceeded");
        try {
            out.close();
        } catch (IOException _) {
            // lost connection: the response is over anyway
        }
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
        if (encoding == null || "identity".equalsIgnoreCase(encoding)) return;
        // Buffered H1 V1: outbound encoding not supported (frames are emitted
        // as identity; handler may compress payload itself if desired).
        throw new UnsupportedOperationException(
                "response encoding not supported in HTTP/1.1 gRPC-Web fallback (use HTTP/2 endpoint)");
    }

    synchronized boolean isCompleted() {
        return completed;
    }

    String responseContentType() {
        return defaultContentType(mode);
    }

    static String acceptEncodingHeader() {
        return SERVER_ACCEPT_ENCODING;
    }

    // ----------------------------------------------------------------------
    // Framing helpers (local copies to avoid dependency on chappe-http)
    // ----------------------------------------------------------------------

    private static byte[] encodeMessageFrame(byte[] payload) {
        int len = payload.length;
        byte[] out = new byte[5 + len];
        out[0] = 0;
        out[1] = (byte) ((len >>> 24) & 0xFF);
        out[2] = (byte) ((len >>> 16) & 0xFF);
        out[3] = (byte) ((len >>> 8) & 0xFF);
        out[4] = (byte) (len & 0xFF);
        System.arraycopy(payload, 0, out, 5, len);
        return out;
    }

    private static byte[] encodeTrailerFrame(Headers trailers) {
        var sb = new StringBuilder();
        for (var entry : trailers) {
            sb.append(entry.name().toLowerCase(Locale.ROOT))
                    .append(':')
                    .append(entry.value())
                    .append("\r\n");
        }
        byte[] payload = sb.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        int len = payload.length;
        byte[] out = new byte[5 + len];
        out[0] = TRAILER_FLAG;
        out[1] = (byte) ((len >>> 24) & 0xFF);
        out[2] = (byte) ((len >>> 16) & 0xFF);
        out[3] = (byte) ((len >>> 8) & 0xFF);
        out[4] = (byte) (len & 0xFF);
        System.arraycopy(payload, 0, out, 5, len);
        return out;
    }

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
     * Parses {@code grpc-timeout} (gRPC RFC). Local copy of the logic available
     * in {@code chappe-http} — avoids an inverted dependency for the H1 fallback.
     */
    private static long parseTimeoutNanos(String value) {
        if (value == null || value.length() < 2 || value.length() > 9) return -1L;
        char unit = value.charAt(value.length() - 1);
        String digits = value.substring(0, value.length() - 1);
        long n;
        try {
            n = Long.parseLong(digits);
        } catch (NumberFormatException _) {
            return -1L;
        }
        if (n <= 0) return -1L;
        return switch (unit) {
            case 'n' -> n;
            case 'u' -> safeMul(n, 1_000L);
            case 'm' -> safeMul(n, 1_000_000L);
            case 'S' -> safeMul(n, 1_000_000_000L);
            case 'M' -> safeMul(n, 60L * 1_000_000_000L);
            case 'H' -> safeMul(n, 3_600L * 1_000_000_000L);
            default -> -1L;
        };
    }

    private static long safeMul(long a, long b) {
        try {
            return Math.multiplyExact(a, b);
        } catch (ArithmeticException _) {
            return Long.MAX_VALUE;
        }
    }
}
