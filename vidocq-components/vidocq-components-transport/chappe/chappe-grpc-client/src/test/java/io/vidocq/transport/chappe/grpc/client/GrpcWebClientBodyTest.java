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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@link GrpcWebClient} against a fake gRPC-Web server on a raw socket, which writes the response body exactly as each
 * test needs it: Base64 chunks of the text mode cut anywhere, a body that stalls or trickles.
 */
class GrpcWebClientBodyTest {

    private static final byte[] OK_TRAILERS = trailerFrame("grpc-status:0\r\n");

    private ServerSocket listener;
    private final CountDownLatch connectionClosed = new CountDownLatch(1);

    @AfterEach
    void tearDown() throws IOException {
        if (listener != null) listener.close();
    }

    @Test
    void aTextBodyOfPaddedChunksCutAnywhereIsDecoded() throws Exception {
        // Each frame is encoded on its own, so each carries its padding (7 bytes: "==", 8 and 20 bytes: "=").
        byte[] wire = concat(base64(messageFrame("ab")), base64(messageFrame("cde")), base64(OK_TRAILERS));
        serve("application/grpc-web-text", out -> {
            out.write(header(wire.length));
            // Pieces of 3 bytes: the quads and the segments straddle the writes.
            for (int i = 0; i < wire.length; i += 3) {
                out.write(wire, i, Math.min(3, wire.length - i));
                out.flush();
                pause(5);
            }
        });

        var resp = client(GrpcWebClient.Mode.TEXT, Duration.ofSeconds(10)).serverStream("/svc/M", new byte[] {1});

        assertTrue(resp.isOk(), "status=" + resp.status() + " msg=" + resp.message());
        assertEquals(2, resp.messages().size());
        assertArrayEquals(
                "ab".getBytes(StandardCharsets.US_ASCII), resp.messages().get(0));
        assertArrayEquals(
                "cde".getBytes(StandardCharsets.US_ASCII), resp.messages().get(1));
    }

    @Test
    void aTextBodyWhoseLastChunkHasNoPaddingIsDecoded() throws Exception {
        byte[] padded = base64(messageFrame("ab"));
        String trailers = new String(base64(OK_TRAILERS), StandardCharsets.US_ASCII);
        byte[] wire = concat(padded, trailers.replace("=", "").getBytes(StandardCharsets.US_ASCII));
        serve("application/grpc-web-text", out -> {
            out.write(header(wire.length));
            out.write(wire);
        });

        var resp = client(GrpcWebClient.Mode.TEXT, Duration.ofSeconds(10)).unary("/svc/M", new byte[] {1});

        assertTrue(resp.isOk(), "status=" + resp.status() + " msg=" + resp.message());
        assertArrayEquals(
                "ab".getBytes(StandardCharsets.US_ASCII), resp.firstMessage().orElseThrow());
    }

    /** A length with the top bit set, one past the body, or a frame cut short: an IOException, never an unchecked one. */
    @ParameterizedTest
    @MethodSource("malformedBodies")
    void aBodyThatIsNotASequenceOfFramesFailsWithAnIoException(String name, byte[] wire) throws Exception {
        serve("application/grpc-web", out -> {
            out.write(header(wire.length));
            out.write(wire);
        });
        var client = client(GrpcWebClient.Mode.BINARY, Duration.ofSeconds(10));

        var failure = assertThrows(IOException.class, () -> client.unary("/svc/M", new byte[] {1}), name);

        assertTrue(String.valueOf(failure.getMessage()).contains("truncated gRPC-Web"), failure.getMessage());
    }

    private static Stream<org.junit.jupiter.params.provider.Arguments> malformedBodies() {
        return Stream.of(
                org.junit.jupiter.params.provider.Arguments.of(
                        "a length with the top bit set",
                        new byte[] {0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}),
                org.junit.jupiter.params.provider.Arguments.of(
                        "a length of 2 GiB", new byte[] {0, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xF0}),
                org.junit.jupiter.params.provider.Arguments.of(
                        "a length that overflows past a first frame",
                        concat(messageFrame("a"), new byte[] {0, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xF0})),
                org.junit.jupiter.params.provider.Arguments.of("a prefix cut short", new byte[] {0, 0, 0}),
                org.junit.jupiter.params.provider.Arguments.of("a payload cut short", new byte[] {0, 0, 0, 0, 9, 1}));
    }

    @Test
    void aTextBodyThatIsNotBase64FailsTheCall() throws Exception {
        byte[] wire = "AB=C!!!!".getBytes(StandardCharsets.US_ASCII);
        serve("application/grpc-web-text", out -> {
            out.write(header(wire.length));
            out.write(wire);
        });
        var client = client(GrpcWebClient.Mode.TEXT, Duration.ofSeconds(10));

        var failure = assertThrows(IOException.class, () -> client.unary("/svc/M", new byte[] {1}));

        assertTrue(
                String.valueOf(failure.getMessage()).toLowerCase(Locale.ROOT).contains("base64"),
                String.valueOf(failure.getMessage()));
    }

    @Test
    void aBodyThatStallsEndsTheCallWithDeadlineExceededAndClosesTheConnection() throws Exception {
        serve("application/grpc-web", out -> {
            out.write(header(1000));
            out.write(messageFrame("a"), 0, 3);
            out.flush();
        });

        long start = System.nanoTime();
        var resp = client(GrpcWebClient.Mode.BINARY, Duration.ofMillis(300)).unary("/svc/M", new byte[] {1});
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertEquals(GrpcWebClient.Status.DEADLINE_EXCEEDED, resp.status(), String.valueOf(resp.message()));
        assertTrue(resp.message().contains("300"), resp.message());
        assertEquals(0, resp.messages().size());
        assertTrue(elapsed < 10_000, "took " + elapsed + " ms");
        assertTrue(connectionClosed.await(10, TimeUnit.SECONDS), "the client kept the connection open");
    }

    @Test
    void aBodyThatTricklesIsCutAtTheBodyTimeoutWhateverItsPace() throws Exception {
        serve("application/grpc-web", out -> {
            out.write(header(100_000));
            out.write(messageFrame("x".repeat(99_995)), 0, 5);
            for (int i = 0; i < 99_995; i++) {
                out.write('x');
                out.flush();
                pause(50);
            }
        });

        long start = System.nanoTime();
        var resp = client(GrpcWebClient.Mode.BINARY, Duration.ofSeconds(1)).unary("/svc/M", new byte[] {1});
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertEquals(GrpcWebClient.Status.DEADLINE_EXCEEDED, resp.status(), String.valueOf(resp.message()));
        assertTrue(elapsed < 10_000, "took " + elapsed + " ms");
    }

    static Stream<Duration> unboundedBodyTimeouts() {
        return Stream.of(
                Duration.ZERO,
                Duration.ofSeconds(-1),
                ChronoUnit.FOREVER.getDuration(),
                Duration.ofSeconds(Long.MAX_VALUE));
    }

    @ParameterizedTest
    @MethodSource("unboundedBodyTimeouts")
    void aBodyTimeoutOfZeroNegativeOrBeyondNanosecondsDoesNotCutTheBody(Duration bodyTimeout) throws Exception {
        byte[] wire = concat(messageFrame("ok"), OK_TRAILERS);
        serve("application/grpc-web", out -> {
            out.write(header(wire.length));
            out.write(wire, 0, 4);
            out.flush();
            pause(300);
            out.write(wire, 4, wire.length - 4);
        });

        var resp = client(GrpcWebClient.Mode.BINARY, bodyTimeout).unary("/svc/M", new byte[] {1});

        assertTrue(resp.isOk(), "status=" + resp.status() + " msg=" + resp.message());
        assertArrayEquals(
                "ok".getBytes(StandardCharsets.US_ASCII), resp.firstMessage().orElseThrow());
    }

    @Test
    void aTextCallAnsweredWithAnotherStatusReportsTheStatusNotTheBody() throws Exception {
        byte[] page = "<html><body>Bad Gateway</body></html>".getBytes(StandardCharsets.US_ASCII);
        serve("502 Bad Gateway", "text/html", out -> {
            out.write(header(page.length));
            out.write(page);
        });
        var client = client(GrpcWebClient.Mode.TEXT, Duration.ofSeconds(10));

        var failure = assertThrows(IOException.class, () -> client.unary("/svc/M", new byte[] {1}));

        assertTrue(String.valueOf(failure.getMessage()).contains("HTTP 502"), String.valueOf(failure.getMessage()));
    }

    static Stream<GrpcWebClient.Mode> modes() {
        return Stream.of(GrpcWebClient.Mode.values());
    }

    @ParameterizedTest
    @MethodSource("modes")
    void aBodyOverTheLimitEndsTheCallWithResourceExhausted(GrpcWebClient.Mode mode) throws Exception {
        byte[] frames = concat(messageFrame("x".repeat(60)), OK_TRAILERS);
        byte[] wire = mode == GrpcWebClient.Mode.TEXT ? base64(frames) : frames;
        serve(contentType(mode), out -> {
            out.write(header(wire.length));
            out.write(wire);
        });

        var resp = client(mode, Duration.ofSeconds(10), 32).unary("/svc/M", new byte[] {1});

        assertEquals(GrpcWebClient.Status.RESOURCE_EXHAUSTED, resp.status(), String.valueOf(resp.message()));
        assertTrue(resp.message().contains("32"), resp.message());
        assertEquals(0, resp.messages().size());
    }

    @Test
    void aTextBodyPastTheLimitOnlyOnItsLastUnpaddedQuadEndsWithResourceExhausted() throws Exception {
        // 7 bytes framed: two whole quads give 6 bytes, the last unpadded "xx" gives the 7th at the end of the body.
        String encoded = new String(base64(messageFrame("ab")), StandardCharsets.US_ASCII).replace("=", "");
        byte[] wire = encoded.getBytes(StandardCharsets.US_ASCII);
        serve(contentType(GrpcWebClient.Mode.TEXT), out -> {
            out.write(header(wire.length));
            out.write(wire);
        });

        var resp = client(GrpcWebClient.Mode.TEXT, Duration.ofSeconds(10), 6).unary("/svc/M", new byte[] {1});

        assertEquals(GrpcWebClient.Status.RESOURCE_EXHAUSTED, resp.status(), String.valueOf(resp.message()));
    }

    @Test
    void aTextBodyEndingWithASingleCharacterFailsTheCall() throws Exception {
        byte[] wire = "YWJjZ".getBytes(StandardCharsets.US_ASCII);
        serve(contentType(GrpcWebClient.Mode.TEXT), out -> {
            out.write(header(wire.length));
            out.write(wire);
        });
        var client = client(GrpcWebClient.Mode.TEXT, Duration.ofSeconds(10));

        var failure = assertThrows(IOException.class, () -> client.unary("/svc/M", new byte[] {1}));

        assertTrue(String.valueOf(failure.getMessage()).contains("Base64"), String.valueOf(failure.getMessage()));
    }

    @Test
    void aBodyCutShortByTheServerFailsTheCall() throws Exception {
        serve(contentType(GrpcWebClient.Mode.BINARY), out -> {
            out.write(header(100));
            out.write(messageFrame("abc"));
            out.flush();
            out.close();
        });
        var client = client(GrpcWebClient.Mode.BINARY, Duration.ofSeconds(10));

        assertThrows(IOException.class, () -> client.unary("/svc/M", new byte[] {1}));
    }

    @Test
    void aBinaryCallAnsweredWithAnotherStatusReportsTheStatus() throws Exception {
        serve("503 Service Unavailable", "text/plain", out -> out.write(header(0)));
        var client = client(GrpcWebClient.Mode.BINARY, Duration.ofSeconds(10));

        var failure = assertThrows(IOException.class, () -> client.unary("/svc/M", new byte[] {1}));

        assertTrue(String.valueOf(failure.getMessage()).contains("HTTP 503"), String.valueOf(failure.getMessage()));
    }

    private static String contentType(GrpcWebClient.Mode mode) {
        return mode == GrpcWebClient.Mode.TEXT ? "application/grpc-web-text" : "application/grpc-web";
    }

    @Test
    void theBodyTimeoutIsRequired() {
        var builder = GrpcWebClient.builder();
        assertThrows(NullPointerException.class, () -> builder.bodyTimeout(null));
    }

    private interface BodyWriter {
        void write(OutputStream out) throws IOException;
    }

    private void serve(String contentType, BodyWriter writer) throws IOException {
        serve("200 OK", contentType, writer);
    }

    /** Accepts one connection, reads the request, then writes the response with {@code writer}. */
    private void serve(String status, String contentType, BodyWriter writer) throws IOException {
        listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            try (Socket socket = listener.accept()) {
                InputStream in = socket.getInputStream();
                readRequest(in);
                OutputStream out = socket.getOutputStream();
                out.write(("HTTP/1.1 " + status + "\r\ncontent-type: " + contentType + "\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                writer.write(out);
                out.flush();
                // Hold the connection until the client lets it go.
                while (in.read() >= 0) {
                    // Nothing more is expected from the client.
                }
            } catch (IOException _) {
                // The client closed the connection.
            } finally {
                connectionClosed.countDown();
            }
        });
    }

    private static void readRequest(InputStream in) throws IOException {
        var head = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            head.write(b);
            if (head.size() >= 4 && head.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) break;
        }
        int length = 0;
        for (String line : head.toString(StandardCharsets.US_ASCII).split("\r\n", -1)) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                length = Integer.parseInt(
                        line.substring("content-length:".length()).trim());
            }
        }
        in.readNBytes(length);
    }

    private static byte[] header(int contentLength) {
        return ("content-length: " + contentLength + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private GrpcWebClient client(GrpcWebClient.Mode mode, Duration bodyTimeout) {
        return client(mode, bodyTimeout, GrpcWebClient.DEFAULT_MAX_RESPONSE_SIZE);
    }

    private GrpcWebClient client(GrpcWebClient.Mode mode, Duration bodyTimeout, int maxResponseSize) {
        return GrpcWebClient.builder()
                .baseUri(URI.create("http://127.0.0.1:" + listener.getLocalPort()))
                .mode(mode)
                .bodyTimeout(bodyTimeout)
                .maxResponseSize(maxResponseSize)
                .httpClient(HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .build())
                .build();
    }

    private static void pause(long millis) {
        try {
            if (new CountDownLatch(1).await(millis, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("never counted down");
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static byte[] messageFrame(String payload) {
        return frame(0, payload.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] trailerFrame(String trailers) {
        return frame(0x80, trailers.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] frame(int flag, byte[] payload) {
        byte[] out = new byte[5 + payload.length];
        out[0] = (byte) flag;
        out[1] = (byte) (payload.length >>> 24);
        out[2] = (byte) (payload.length >>> 16);
        out[3] = (byte) (payload.length >>> 8);
        out[4] = (byte) payload.length;
        System.arraycopy(payload, 0, out, 5, payload.length);
        return out;
    }

    private static byte[] base64(byte[] bytes) {
        return Base64.getEncoder().encode(bytes);
    }

    private static byte[] concat(byte[]... parts) {
        int length = Arrays.stream(parts).mapToInt(p -> p.length).sum();
        byte[] out = new byte[length];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }
}
