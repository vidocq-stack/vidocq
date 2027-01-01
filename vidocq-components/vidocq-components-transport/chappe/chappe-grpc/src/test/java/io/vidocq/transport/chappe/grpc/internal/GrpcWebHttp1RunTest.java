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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.HttpMethod;
import io.vidocq.transport.chappe.api.HttpVersion;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.grpc.GrpcHandler;
import io.vidocq.transport.chappe.grpc.GrpcStatus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A gRPC-Web call over HTTP/1.1 is run by the body of its response: it ends at its {@code grpc-timeout}, its handler
 * sees it cancelled, and a request body that cannot be read ends it without an exception (BUG-20270101-104,
 * BUG-20270101-105).
 */
@Timeout(30)
class GrpcWebHttp1RunTest {

    private static final int GRPC_STATUS_DEADLINE = GrpcStatus.DEADLINE_EXCEEDED;

    /** Runs the route over HTTP/1.1 with {@code timeout} as {@code grpc-timeout} (none when null); the response body. */
    private static String run(String timeout, Body requestBody, GrpcHandler handler) throws IOException {
        var headers = Headers.builder().add("content-type", "application/grpc-web");
        if (timeout != null) headers.add("grpc-timeout", timeout);
        var response = new GrpcRoute(handler, false, true).handle(new Post(headers.build(), requestBody));
        try (InputStream in = response.body().asInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void aHandlerThatWaitsWithoutSendingIsCancelledAndEndedAtTheDeadline() throws Exception {
        var sawCancel = new AtomicBoolean();
        var ended = new CountDownLatch(1);

        long start = System.nanoTime();
        String response = run("200m", Body.empty(), call -> {
            try {
                for (int i = 0; i < 400 && !call.isCancelled(); i++) Thread.sleep(25); // NOSONAR java:S2925
                sawCancel.set(call.isCancelled());
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } finally {
                ended.countDown();
            }
        });
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(response.contains("grpc-status:" + GRPC_STATUS_DEADLINE), response);
        assertTrue(elapsedMs < 5_000, "the response ended at the deadline, not with the handler: " + elapsedMs);
        assertTrue(ended.await(10, TimeUnit.SECONDS));
        assertTrue(sawCancel.get(), "the handler saw its call cancelled");
    }

    @Test
    void aCallThatEndsBeforeItsDeadlineIsNotExpired() throws Exception {
        String response = run("30S", Body.empty(), call -> call.send(new byte[] {1, 2, 3}));

        assertTrue(response.contains("grpc-status:" + GrpcStatus.OK), response);
        assertFalse(response.contains("grpc-status:" + GRPC_STATUS_DEADLINE), response);
    }

    @Test
    void aCallTheHandlerCompletedKeepsItsStatusWhenTheDeadlinePasses() throws Exception {
        var sawCancel = new AtomicBoolean();

        String response = run("150m", Body.empty(), call -> {
            call.complete(GrpcStatus.NOT_FOUND, "no such thing");
            try {
                for (int i = 0; i < 400 && !call.isCancelled(); i++) Thread.sleep(25); // NOSONAR java:S2925
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            sawCancel.set(call.isCancelled());
        });

        assertTrue(response.contains("grpc-status:" + GrpcStatus.NOT_FOUND), response);
        assertFalse(response.contains("grpc-status:" + GRPC_STATUS_DEADLINE), response);
        assertTrue(sawCancel.get(), "the call is cancelled at its deadline even when it is complete");
    }

    @Test
    void aHandlerThatEndsInterruptedStillEndsItsCall() throws Exception {
        String response = run("30S", Body.empty(), call -> {
            call.complete(GrpcStatus.OK, "");
            Thread.currentThread().interrupt(); // the wait for the deadline thread is interrupted
        });

        assertTrue(response.contains("grpc-status:" + GrpcStatus.OK), response);
    }

    @Test
    void aRequestBodyThatCannotBeReadEndsTheCallWithNoResponseBytes() throws Exception {
        var handled = new AtomicBoolean();
        Body unreadable = new FailingBody();

        String response = run(null, unreadable, _ -> handled.set(true));

        assertEquals("", response);
        assertFalse(handled.get(), "the handler never ran");
    }

    @Test
    void theDeadlineOfACallWhoseConnectionIsGoneEndsItQuietly() throws Exception {
        var out = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("connection lost");
            }

            @Override
            public void close() throws IOException {
                throw new IOException("connection lost");
            }
        };
        var call = new GrpcWebBufferedCall(
                new Post(Headers.of("content-type", "application/grpc-web"), Body.empty()),
                out,
                GrpcWebDispatch.Mode.BINARY);

        call.expire();

        assertTrue(call.isCancelled());
        assertTrue(call.isCompleted(), "the call ended, whether or not its status reached the client");
    }

    /** A body whose stream fails at its first read. */
    private static final class FailingBody implements Body {
        @Override
        public long contentLength() {
            return -1;
        }

        @Override
        public InputStream asInputStream() {
            return new InputStream() {
                @Override
                public int read() throws IOException {
                    throw new IOException("body cut short");
                }
            };
        }

        @Override
        public Flow.Publisher<ByteBuffer> asPublisher() {
            throw new UnsupportedOperationException();
        }
    }

    /** A {@code POST /svc/M} over HTTP/1.1 of these headers and this body. */
    private record Post(Headers headers, Body body) implements Request {
        @Override
        public HttpVersion version() {
            return HttpVersion.HTTP_1_1;
        }

        @Override
        public HttpMethod method() {
            return HttpMethod.POST;
        }

        @Override
        public String path() {
            return "/svc/M";
        }

        @Override
        public URI uri() {
            return URI.create("http://localhost/svc/M");
        }

        @Override
        public String query() {
            return null;
        }

        @Override
        public Map<String, String> pathParams() {
            return Map.of();
        }

        @Override
        public Map<String, String> queryParams() {
            return Map.of();
        }
    }
}
