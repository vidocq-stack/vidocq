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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

import org.junit.jupiter.api.Test;

/**
 * {@link GrpcWebClient#unary} and {@link GrpcWebClient#serverStream} over a fake {@link HttpClient} that hands the
 * response to the client's body subscriber at once, in the chunks each test chooses: no socket, no timing.
 */
class GrpcWebClientInvokeTest {

    private static final byte[] OK_TRAILERS = frame(0x80, "grpc-status:0\r\n");
    private static final String PATH = "/svc/Method";

    @Test
    void aBinaryCallSendsAFramedRequestAndReadsMessagesAndTrailers() throws Exception {
        byte[] trailers = frame(0x80, "grpc-status: 7\r\nGrpc-Message: no\r\nx: y\r\n\r\nbad");
        var http = new FakeHttpClient(200, frame(0, "one"), frame(0, "two"), trailers);
        var client = client(http, GrpcWebClient.Mode.BINARY).build();

        var resp = client.serverStream(PATH, ascii("hi"));

        assertEquals(GrpcWebClient.Status.PERMISSION_DENIED, resp.status());
        assertEquals("no", resp.message());
        assertEquals("y", resp.trailers().get("x"));
        assertEquals(2, resp.messages().size());
        assertArrayEquals(ascii("two"), resp.messages().get(1));
        assertArrayEquals(frame(0, "hi"), http.requestBody);
        assertEquals(Optional.of("application/grpc-web"), http.request.headers().firstValue("content-type"));
        assertEquals(Optional.of("application/grpc-web"), http.request.headers().firstValue("accept"));
        assertEquals(Optional.of("trailers"), http.request.headers().firstValue("te"));
        assertEquals(Optional.of(Duration.ofSeconds(7)), http.request.timeout());
        assertEquals(URI.create("http://fake" + PATH), http.request.uri());
    }

    @Test
    void aTextCallSendsBase64AndDecodesPaddedSegmentsSplitAnywhere() throws Exception {
        byte[] wire = concat(base64(frame(0, "ab")), base64(frame(0, "cde")), base64(OK_TRAILERS));
        var http = new FakeHttpClient(200, split(wire, 3));
        var client = client(http, GrpcWebClient.Mode.TEXT).build();

        var resp = client.unary(PATH, ascii("hi"));

        assertTrue(resp.isOk(), "status=" + resp.status() + " msg=" + resp.message());
        assertArrayEquals(ascii("ab"), resp.firstMessage().orElseThrow());
        assertArrayEquals(ascii("cde"), resp.messages().get(1));
        assertArrayEquals(base64(frame(0, "hi")), http.requestBody);
        assertEquals(
                Optional.of("application/grpc-web-text"), http.request.headers().firstValue("content-type"));
    }

    @Test
    void anEmptyTextBodyHasNoMessageAndNoStatus() throws Exception {
        var client = client(new FakeHttpClient(200), GrpcWebClient.Mode.TEXT).build();

        var resp = client.unary(PATH, new byte[0]);

        assertEquals(0, resp.messages().size());
        assertEquals(-1, resp.status());
    }

    @Test
    void aStatusThatIsNotANumberIsMinusOne() throws Exception {
        var client = client(new FakeHttpClient(200, frame(0x80, "grpc-status: x\r\n")), GrpcWebClient.Mode.BINARY)
                .build();

        assertEquals(-1, client.unary(PATH, new byte[0]).status());
    }

    @Test
    void anotherStatusFailsWithTheStatusAndItsBodyIsNotRead() {
        var http = new FakeHttpClient(502, ascii("<html>Bad Gateway</html>"));
        var client = client(http, GrpcWebClient.Mode.TEXT).build();

        var failure = assertThrows(IOException.class, () -> client.unary(PATH, new byte[0]));

        assertTrue(failure.getMessage().startsWith("HTTP 502 from gRPC-Web endpoint"), failure.getMessage());
        assertTrue(http.cancelled, "the body of a 502 was read");
    }

    @Test
    void anotherStatusWithAnEmptyBodyFailsWithTheStatus() {
        var client = client(new FakeHttpClient(404), GrpcWebClient.Mode.BINARY).build();

        var failure = assertThrows(IOException.class, () -> client.unary(PATH, new byte[0]));

        assertTrue(failure.getMessage().startsWith("HTTP 404"), failure.getMessage());
    }

    @Test
    void aBinaryBodyOverTheLimitEndsWithResourceExhausted() throws Exception {
        var http = new FakeHttpClient(200, frame(0, "0123456789"), OK_TRAILERS);
        var client = client(http, GrpcWebClient.Mode.BINARY).maxResponseSize(12).build();

        var resp = client.unary(PATH, new byte[0]);

        assertEquals(GrpcWebClient.Status.RESOURCE_EXHAUSTED, resp.status());
        assertTrue(resp.message().contains("12 bytes"), resp.message());
        assertTrue(http.cancelled);
    }

    @Test
    void aTextBodyOverTheLimitOnceDecodedEndsWithResourceExhausted() throws Exception {
        var http = new FakeHttpClient(200, base64(frame(0, "0123456789")));
        var client = client(http, GrpcWebClient.Mode.TEXT).maxResponseSize(12).build();

        assertEquals(
                GrpcWebClient.Status.RESOURCE_EXHAUSTED,
                client.unary(PATH, new byte[0]).status());
    }

    @Test
    void aTextBodyThatIsNotBase64FailsWithAnIoException() {
        var client = client(new FakeHttpClient(200, ascii("AB=C")), GrpcWebClient.Mode.TEXT)
                .build();

        var failure = assertThrows(IOException.class, () -> client.unary(PATH, new byte[0]));

        assertTrue(failure.getMessage().contains("not Base64"), failure.getMessage());
    }

    @Test
    void aBodyThatDoesNotEndWithinTheBodyTimeoutEndsWithDeadlineExceeded() throws Exception {
        var http = new FakeHttpClient(200, frame(0, "ab")).stalled();
        var client = client(http, GrpcWebClient.Mode.BINARY)
                .bodyTimeout(Duration.ofMillis(20))
                .build();

        var resp = client.unary(PATH, new byte[0]);

        assertEquals(GrpcWebClient.Status.DEADLINE_EXCEEDED, resp.status());
        assertTrue(resp.message().contains("20 ms"), resp.message());
        assertTrue(http.cancelled, "the exchange was not cancelled");
    }

    @Test
    void aBodyTimeoutOfZeroNegativeOrPastNanosecondsLeavesACompleteBodyAlone() throws Exception {
        for (Duration timeout : List.of(
                Duration.ZERO,
                Duration.ofSeconds(-1),
                ChronoUnit.FOREVER.getDuration(),
                Duration.ofSeconds(Long.MAX_VALUE))) {
            var http = new FakeHttpClient(200, frame(0, "ok"), OK_TRAILERS);
            var client =
                    client(http, GrpcWebClient.Mode.BINARY).bodyTimeout(timeout).build();

            var resp = client.unary(PATH, new byte[0]);

            assertTrue(resp.isOk(), timeout + ": status=" + resp.status());
            assertArrayEquals(ascii("ok"), resp.firstMessage().orElseThrow());
        }
    }

    @Test
    void aFailureOfTheExchangeReachesTheCaller() {
        var http = new FakeHttpClient(200, frame(0, "ab")).failing(new IOException("reset by peer"));
        var client = client(http, GrpcWebClient.Mode.BINARY).build();

        var failure = assertThrows(IOException.class, () -> client.unary(PATH, new byte[0]));

        assertEquals("reset by peer", failure.getMessage());
    }

    @Test
    void theBuilderChecksItsValuesAndKeepsItsDefaults() {
        var builder = GrpcWebClient.builder();
        assertThrows(NullPointerException.class, () -> builder.bodyTimeout(null));
        assertThrows(IllegalArgumentException.class, () -> builder.maxResponseSize(0));
        assertEquals(30, GrpcWebClient.DEFAULT_BODY_TIMEOUT.toSeconds());

        var client = builder.baseUri(URI.create("http://fake"))
                .bodyTimeout(Duration.ofMillis(1))
                .build();
        assertNotNull(client.httpClient());
        assertEquals(GrpcWebClient.Mode.BINARY, client.mode());
        assertEquals(URI.create("http://fake"), client.baseUri());
    }

    private static GrpcWebClient.Builder client(HttpClient http, GrpcWebClient.Mode mode) {
        return GrpcWebClient.builder()
                .baseUri(URI.create("http://fake"))
                .mode(mode)
                .timeout(Duration.ofSeconds(7))
                .httpClient(http);
    }

    /** Answers every request at once with a status and a body in the given chunks, then ends, stalls or fails. */
    private static final class FakeHttpClient extends HttpClient {

        private final int status;
        private final List<byte[]> chunks;
        private boolean stalls;
        private IOException failure;
        HttpRequest request;
        byte[] requestBody;
        volatile boolean cancelled;

        FakeHttpClient(int status, byte[]... chunks) {
            this.status = status;
            this.chunks = List.of(chunks);
        }

        FakeHttpClient(int status, List<byte[]> chunks) {
            this.status = status;
            this.chunks = chunks;
        }

        FakeHttpClient stalled() {
            stalls = true;
            return this;
        }

        FakeHttpClient failing(IOException failure) {
            this.failure = failure;
            return this;
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException {
            this.request = req;
            this.requestBody = readBody(req);
            var headers = HttpHeaders.of(Map.of(), (n, v) -> true);
            HttpResponse.ResponseInfo info = new HttpResponse.ResponseInfo() {
                @Override
                public int statusCode() {
                    return status;
                }

                @Override
                public HttpHeaders headers() {
                    return headers;
                }

                @Override
                public Version version() {
                    return Version.HTTP_1_1;
                }
            };
            HttpResponse.BodySubscriber<T> subscriber = handler.apply(info);
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long n) {
                    // Every chunk is pushed below.
                }

                @Override
                public void cancel() {
                    cancelled = true;
                }
            });
            for (byte[] chunk : chunks) {
                if (cancelled) break;
                subscriber.onNext(List.of(ByteBuffer.wrap(chunk)));
            }
            if (failure != null) {
                subscriber.onError(failure);
            } else if (!stalls) {
                subscriber.onComplete();
            }
            T body;
            try {
                body = subscriber.getBody().toCompletableFuture().get(10, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
            } catch (TimeoutException e) {
                throw new IOException("the body never ended", e);
            }
            return new FakeResponse<>(status, req, headers, body);
        }

        private static byte[] readBody(HttpRequest req) {
            var out = new ByteArrayOutputStream();
            var done = new CompletableFuture<Void>();
            req.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(ByteBuffer item) {
                    byte[] bytes = new byte[item.remaining()];
                    item.get(bytes);
                    out.writeBytes(bytes);
                }

                @Override
                public void onError(Throwable t) {
                    done.completeExceptionally(t);
                }

                @Override
                public void onComplete() {
                    done.complete(null);
                }
            });
            done.join();
            return out.toByteArray();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest req, HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest req, HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> push) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            return null;
        }

        @Override
        public SSLParameters sslParameters() {
            return null;
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }

    private record FakeResponse<T>(int statusCode, HttpRequest request, HttpHeaders headers, T body)
            implements HttpResponse<T> {

        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] frame(int flag, String payload) {
        byte[] bytes = ascii(payload);
        byte[] out = new byte[5 + bytes.length];
        out[0] = (byte) flag;
        out[1] = (byte) (bytes.length >>> 24);
        out[2] = (byte) (bytes.length >>> 16);
        out[3] = (byte) (bytes.length >>> 8);
        out[4] = (byte) bytes.length;
        System.arraycopy(bytes, 0, out, 5, bytes.length);
        return out;
    }

    private static byte[] base64(byte[] bytes) {
        return Base64.getEncoder().encode(bytes);
    }

    private static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }

    private static List<byte[]> split(byte[] bytes, int size) {
        var pieces = new ArrayList<byte[]>();
        for (int i = 0; i < bytes.length; i += size) {
            pieces.add(Arrays.copyOfRange(bytes, i, Math.min(bytes.length, i + size)));
        }
        return pieces;
    }
}
