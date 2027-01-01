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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/**
 * Java <b>gRPC-Web</b> client, zero external dependencies (based on the JDK's {@link HttpClient}).
 * <p>
 * Why gRPC-Web instead of standard gRPC? {@code java.net.http.HttpClient} does not provide
 * access to HTTP/2 trailers (documented upstream), while {@code grpc-status} is carried
 * precisely in a trailer. gRPC-Web serializes trailers inline in the response body
 * (DATA frame with {@code 0x80} prefix), so they can be read from HttpClient.
 *
 * <p><b>Supported modes:</b>
 * <ul>
 *   <li>{@link #unary}: 1 message in → 1 message out + trailers</li>
 *   <li>{@link #serverStream}: 1 message in → N messages out + trailers (collected)</li>
 * </ul>
 * <p><b>Out of scope for v1:</b> client-streaming and bidi-streaming (HttpClient does not support
 * full duplex on the request body side), native gRPC (requires a custom HTTP/2 client).
 *
 * <p><b>Body mode:</b> {@link Mode#BINARY} (content type {@code application/grpc-web})
 * by default, or {@link Mode#TEXT} ({@code application/grpc-web-text} with Base64).
 *
 * <p>Usage:
 * <pre>{@code
 * var client = GrpcWebClient.builder()
 *         .baseUri(URI.create("http://127.0.0.1:8080"))
 *         .build();
 * var resp = client.unary("/echo.EchoService/Echo", "hello".getBytes(UTF_8));
 * if (resp.isOk()) System.out.println(new String(resp.firstMessage().orElseThrow(), UTF_8));
 * }</pre>
 */
public final class GrpcWebClient {

    /** Transport encoding chosen for request/response bodies. */
    public enum Mode {
        /** {@code application/grpc-web}: raw binary payload. */
        BINARY,
        /** {@code application/grpc-web-text}: the entire body Base64-encoded. */
        TEXT
    }

    /** The largest response body accepted by default: 4 MiB, the default largest message of gRPC implementations. */
    public static final int DEFAULT_MAX_RESPONSE_SIZE = 4 * 1024 * 1024;

    /** The longest time a response body may take to arrive by default, from the response headers: 30 s. */
    public static final Duration DEFAULT_BODY_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient httpClient;
    private final URI baseUri;
    private final Mode mode;
    private final Duration timeout;
    private final int maxResponseSize;
    private final Duration bodyTimeout;

    private GrpcWebClient(Builder b) {
        this.httpClient = b.httpClient != null
                ? b.httpClient
                : HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_2)
                        .connectTimeout(b.connectTimeout)
                        .build();
        this.baseUri = Objects.requireNonNull(b.baseUri, "baseUri");
        this.mode = b.mode;
        this.timeout = b.timeout;
        this.maxResponseSize = b.maxResponseSize;
        this.bodyTimeout = b.bodyTimeout;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Unary call: sends one message, waits for one message + trailers.
     *
     * @param path gRPC path ({@code /service.Name/Method}) — concatenated with {@code baseUri}
     * @param requestPayload opaque request bytes (protobuf/JSON serialization is the
     *                       caller's responsibility)
     */
    public GrpcWebResponse unary(String path, byte[] requestPayload) throws IOException, InterruptedException {
        return invoke(path, requestPayload);
    }

    /**
     * Server-streaming call: sends one message, collects the N received messages + trailers.
     * <p>
     * V1: the entire body is read at once and then parsed. Incremental streaming (callback
     * on each message) may come in a later iteration if needed.
     */
    public GrpcWebResponse serverStream(String path, byte[] requestPayload) throws IOException, InterruptedException {
        return invoke(path, requestPayload);
    }

    private GrpcWebResponse invoke(String path, byte[] requestPayload) throws IOException, InterruptedException {
        URI uri = baseUri.resolve(path);
        byte[] framedRequest = encodeMessageFrame(requestPayload, false);
        byte[] bodyOnWire = (mode == Mode.TEXT) ? Base64.getEncoder().encode(framedRequest) : framedRequest;

        String contentType = (mode == Mode.TEXT) ? "application/grpc-web-text" : "application/grpc-web";
        var req = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(timeout)
                .header("content-type", contentType)
                .header("accept", contentType)
                .header("te", "trailers")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bodyOnWire))
                .build();
        var collector = new BoundedBody(mode == Mode.TEXT ? new Base64Chunks() : null, maxResponseSize, bodyTimeout);
        // The body of another status (a proxy's HTML page) is not read: its first byte cancels the exchange.
        HttpResponse<byte[]> resp = httpClient.send(
                req, info -> info.statusCode() == 200 ? collector : new BoundedBody(null, 0, bodyTimeout));

        if (resp.statusCode() != 200) {
            throw new IOException("HTTP " + resp.statusCode() + " from gRPC-Web endpoint " + uri);
        }
        byte[] body = resp.body();
        if (body != null) return parseBody(body);
        if (collector.tooLarge) {
            return failure(
                    Status.RESOURCE_EXHAUSTED,
                    "The gRPC-Web response body is larger than the limit of " + maxResponseSize + " bytes");
        }
        return failure(
                Status.DEADLINE_EXCEEDED,
                "The gRPC-Web response body did not arrive within " + bodyTimeout.toMillis() + " ms");
    }

    private static GrpcWebResponse failure(int status, String message) {
        return new GrpcWebResponse(List.of(), status, message, Map.of());
    }

    /**
     * Collects a response body up to {@code limit} bytes, decoded from Base64 first when {@code text} is set. Past
     * the limit, or past {@code timeout} from the response headers, it stops reading, cancels the exchange and gives
     * {@code null}: the body is never buffered whole, whatever the server sends, nor read for as long as it likes.
     */
    static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {

        private static final Duration MAX_NANOS = Duration.ofNanos(Long.MAX_VALUE);
        private final Base64Chunks text;
        private final long limit;
        private final Duration timeout;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        /** Set before the body completes with {@code null} for its size; a {@code null} body without it timed out. */
        private volatile boolean tooLarge;

        BoundedBody(Base64Chunks text, long limit, Duration timeout) {
            this.text = text;
            this.limit = limit;
            this.timeout = timeout;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (timeout.isPositive()) {
                // The scheduled completion is dropped as soon as the body completes otherwise.
                result.completeOnTimeout(null, saturatedNanos(timeout), TimeUnit.NANOSECONDS);
            }
            // Only the cancellation on a timed-out body matters here: nothing waits on this stage.
            var _ = result.thenAccept(bytes -> {
                if (bytes == null) subscription.cancel();
            });
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                if (!append(buffer)) return;
            }
        }

        /** Adds one buffer to the body; {@code false} when the body ended on it. */
        private boolean append(ByteBuffer buffer) {
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            if (text == null) {
                if (body.size() + (long) bytes.length > limit) return overLimit();
                body.writeBytes(bytes);
                return true;
            }
            try {
                text.decode(bytes, body);
            } catch (IllegalArgumentException e) {
                return malformed(e);
            }
            if (body.size() > limit) return overLimit();
            return true;
        }

        /** {@code duration} in nanoseconds, or about 292 years for a longer one, which cannot be counted in them. */
        private static long saturatedNanos(Duration duration) {
            return duration.compareTo(MAX_NANOS) >= 0 ? Long.MAX_VALUE : duration.toNanos();
        }

        /** Ends the body for its size; its callers checked that it had not ended already. */
        private boolean overLimit() {
            tooLarge = true;
            result.complete(null);
            return false;
        }

        private boolean malformed(IllegalArgumentException e) {
            subscription.cancel();
            result.completeExceptionally(
                    new IOException("The gRPC-Web text response is not Base64: " + e.getMessage(), e));
            return false;
        }

        @Override
        public void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            if (result.isDone()) return;
            if (text != null) {
                try {
                    text.finish(body);
                } catch (IllegalArgumentException e) {
                    malformed(e);
                    return;
                }
                if (body.size() > limit) {
                    overLimit();
                    return;
                }
            }
            result.complete(body.toByteArray());
        }
    }

    /**
     * Decodes a {@code application/grpc-web-text} body as it arrives. The gRPC-Web protocol lets a server encode each
     * part of the body apart, so the body is a run of Base64 segments, each ending with its own padding: a segment
     * ends with every quad that holds a {@code =}. Bytes that do not yet make a whole quad wait for the next chunk.
     * Line breaks are not Base64 here (the MIME form is not gRPC-Web): a body that holds one fails to decode.
     */
    static final class Base64Chunks {

        private static final Base64.Decoder DECODER = Base64.getDecoder();
        private byte[] pending = new byte[0];

        /** Decodes the whole quads of what came so far into {@code out}. */
        void decode(byte[] input, ByteArrayOutputStream out) {
            byte[] data = new byte[pending.length + input.length];
            System.arraycopy(pending, 0, data, 0, pending.length);
            System.arraycopy(input, 0, data, pending.length, input.length);
            int whole = data.length - data.length % 4;
            int start = 0;
            for (int quad = 0; quad < whole; quad += 4) {
                if (data[quad + 3] == '=') {
                    decodeSegment(data, start, quad + 4, out);
                    start = quad + 4;
                }
            }
            decodeSegment(data, start, whole, out);
            pending = Arrays.copyOfRange(data, whole, data.length);
        }

        /** Decodes the last bytes of the body, a final quad sent without its padding. */
        void finish(ByteArrayOutputStream out) {
            decodeSegment(pending, 0, pending.length, out);
            pending = new byte[0];
        }

        private static void decodeSegment(byte[] data, int from, int to, ByteArrayOutputStream out) {
            if (from == to) return;
            ByteBuffer decoded = DECODER.decode(ByteBuffer.wrap(data, from, to - from));
            out.write(decoded.array(), decoded.arrayOffset() + decoded.position(), decoded.remaining());
        }
    }

    /**
     * Encodes a gRPC message (5-byte prefix + payload). The {@code compressed=0} flag
     * is used in v1 — outgoing client-side compression is not exposed.
     */
    private static byte[] encodeMessageFrame(byte[] payload, boolean compressed) {
        int len = payload.length;
        byte[] out = new byte[5 + len];
        out[0] = (byte) (compressed ? 1 : 0);
        out[1] = (byte) ((len >>> 24) & 0xFF);
        out[2] = (byte) ((len >>> 16) & 0xFF);
        out[3] = (byte) ((len >>> 8) & 0xFF);
        out[4] = (byte) (len & 0xFF);
        System.arraycopy(payload, 0, out, 5, len);
        return out;
    }

    /**
     * Parses the gRPC-Web body (sequence of 5-byte-framed records): separates application
     * messages from the final trailer frame ({@code 0x80} prefix).
     *
     * @throws IOException if a frame is cut short, or declares a length past the body: a body that is not a sequence
     *     of frames is a failure of the exchange, as a body that is not Base64 is (BUG-20270101-108)
     */
    private static GrpcWebResponse parseBody(byte[] body) throws IOException {
        var messages = new ArrayList<byte[]>();
        Map<String, String> trailers = new LinkedHashMap<>();
        int i = 0;
        while (i < body.length) {
            if (body.length - i < 5) {
                throw new IOException("truncated gRPC-Web frame at offset " + i);
            }
            byte flag = body[i];
            long len = ((long) (body[i + 1] & 0xFF) << 24)
                    | ((body[i + 2] & 0xFF) << 16)
                    | ((body[i + 3] & 0xFF) << 8)
                    | (body[i + 4] & 0xFF);
            if (len > body.length - i - 5L) {
                throw new IOException("truncated gRPC-Web payload at offset " + i + ", need " + len);
            }
            int end = i + 5 + (int) len;
            byte[] payload = java.util.Arrays.copyOfRange(body, i + 5, end);
            if ((flag & 0x80) != 0) {
                trailers = parseTrailerPayload(payload);
            } else {
                messages.add(payload);
            }
            i = end;
        }
        int status = -1;
        String message = null;
        if (trailers.containsKey("grpc-status")) {
            try {
                status = Integer.parseInt(trailers.get("grpc-status"));
            } catch (NumberFormatException _) {
                status = -1;
            }
            message = trailers.get("grpc-message");
        }
        return new GrpcWebResponse(messages, status, message, trailers);
    }

    private static Map<String, String> parseTrailerPayload(byte[] payload) {
        var map = new LinkedHashMap<String, String>();
        String text = new String(payload, StandardCharsets.US_ASCII);
        for (String line : text.split("\r\n", -1)) {
            // A blank line, or one without a colon, holds no trailer.
            int colon = line.indexOf(':');
            if (colon >= 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = line.substring(colon + 1).trim();
                map.put(name, value);
            }
        }
        return map;
    }

    /** Test hook: allows injecting an {@link HttpClient} configured differently. */
    public HttpClient httpClient() {
        return httpClient;
    }

    public Mode mode() {
        return mode;
    }

    public URI baseUri() {
        return baseUri;
    }

    public static final class Builder {
        private HttpClient httpClient;
        private URI baseUri;
        private Mode mode = Mode.BINARY;
        private Duration timeout = Duration.ofSeconds(30);
        private Duration connectTimeout = Duration.ofSeconds(10);
        private int maxResponseSize = DEFAULT_MAX_RESPONSE_SIZE;
        private Duration bodyTimeout = DEFAULT_BODY_TIMEOUT;

        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        public Builder baseUri(URI baseUri) {
            this.baseUri = baseUri;
            return this;
        }

        public Builder mode(Mode mode) {
            this.mode = Objects.requireNonNull(mode);
            return this;
        }

        /**
         * The longest wait for the response headers, 30 s by default. It does not cover the response body: see
         * {@link #bodyTimeout(Duration)}.
         */
        public Builder timeout(Duration timeout) {
            this.timeout = Objects.requireNonNull(timeout);
            return this;
        }

        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = Objects.requireNonNull(connectTimeout);
            return this;
        }

        /**
         * The largest response body accepted, in bytes, once decoded from Base64 in {@link Mode#TEXT}: every message
         * with its 5-byte prefix, and the trailers; {@value #DEFAULT_MAX_RESPONSE_SIZE} by default, the default
         * largest message of gRPC implementations. A larger body is not read past the limit: the call returns
         * {@link Status#RESOURCE_EXHAUSTED}.
         *
         * @throws IllegalArgumentException if {@code maxResponseSize} is not positive
         */
        public Builder maxResponseSize(int maxResponseSize) {
            if (maxResponseSize <= 0) {
                throw new IllegalArgumentException("maxResponseSize must be positive, not " + maxResponseSize);
            }
            this.maxResponseSize = maxResponseSize;
            return this;
        }

        /**
         * The longest time the whole response body may take to arrive, counted from the response headers;
         * {@link #DEFAULT_BODY_TIMEOUT} (30 s) by default. It bounds the body as a whole, not each read: a server that
         * keeps sending a byte now and then is cut all the same. Past it the call stops reading, cancels the exchange
         * and returns {@link Status#DEADLINE_EXCEEDED}, whose message names the bound. A server-streaming call must
         * end within it: raise it for long streams. With {@link #timeout(Duration)}, a call may last up to
         * {@code timeout + bodyTimeout}, 60 s by default. {@link Duration#ZERO} or a negative value: no bound; a
         * duration too long to count in nanoseconds is taken as about 292 years.
         */
        public Builder bodyTimeout(Duration bodyTimeout) {
            this.bodyTimeout = Objects.requireNonNull(bodyTimeout, "bodyTimeout");
            return this;
        }

        public GrpcWebClient build() {
            return new GrpcWebClient(this);
        }
    }

    /** List of standard gRPC codes exposed to simplify client-side tests/assertions. */
    public static final class Status {
        public static final int OK = 0;
        public static final int CANCELLED = 1;
        public static final int UNKNOWN = 2;
        public static final int INVALID_ARGUMENT = 3;
        public static final int DEADLINE_EXCEEDED = 4;
        public static final int NOT_FOUND = 5;
        public static final int ALREADY_EXISTS = 6;
        public static final int PERMISSION_DENIED = 7;
        public static final int RESOURCE_EXHAUSTED = 8;
        public static final int FAILED_PRECONDITION = 9;
        public static final int ABORTED = 10;
        public static final int OUT_OF_RANGE = 11;
        public static final int UNIMPLEMENTED = 12;
        public static final int INTERNAL = 13;
        public static final int UNAVAILABLE = 14;
        public static final int DATA_LOSS = 15;
        public static final int UNAUTHENTICATED = 16;

        private Status() {}
    }
}
