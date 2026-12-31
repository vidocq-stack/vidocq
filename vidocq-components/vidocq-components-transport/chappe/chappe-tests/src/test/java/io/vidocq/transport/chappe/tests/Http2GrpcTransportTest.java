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
package io.vidocq.transport.chappe.tests;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.Router;
import io.vidocq.transport.chappe.api.Server;
import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcHandler;
import io.vidocq.transport.chappe.grpc.GrpcRoutes;
import io.vidocq.transport.chappe.grpc.GrpcStatus;
import io.vidocq.transport.chappe.grpc.internal.GrpcFrameException;
import io.vidocq.transport.chappe.grpc.internal.GrpcFrameReader;
import io.vidocq.transport.chappe.grpc.internal.GrpcFrameWriter;
import io.vidocq.transport.chappe.http.h2.HpackDecoder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * gRPC transport tests: 4 modes (unary, server-stream, client-stream, bidi)
 * + error cases (handler error, trailers-only) + HTTP/1.1 rejection.
 * <p>
 * Raw HTTP/2 gRPC client: preface + SETTINGS + HEADERS + DATA (5-byte prefix)
 * + optional END_STREAM, and reading of server frames.
 */
class Http2GrpcTransportTest {

    private static final byte[] H2_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private static final int TYPE_DATA = 0x0;
    private static final int TYPE_HEADERS = 0x1;
    private static final int TYPE_SETTINGS = 0x4;
    private static final int FLAG_END_STREAM = 0x1;
    private static final int FLAG_END_HEADERS = 0x4;
    private static final int FLAG_ACK = 0x1;

    private static final int TYPE_RST_STREAM = 0x3;

    private static final int MAX_MESSAGE = GrpcFrameReader.DEFAULT_MAX_MESSAGE_SIZE;

    /** Messages of the maximum size the handlers of one connection may hold inflated at once: 32 MiB. */
    private static final int HELD_AT_ONCE = 8;

    private Server server;
    private int port;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    // ------------------------------------------------------------------
    // 1. Unary RPC: 1 msg in -> 1 msg out -> trailers OK
    // ------------------------------------------------------------------
    @Test
    void unaryEcho() throws Exception {
        startServer("/echo", call -> {
            byte[] req = call.receive();
            assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), req);
            call.send(req);
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            sendGrpcRequest(out, 1, "/echo", true, GrpcFrameWriter.encode("hello".getBytes(StandardCharsets.UTF_8)));
            var seq = readUntilEndStream(in, 1);

            assertEquals("200", seq.initialHeaders().get(":status"));
            assertEquals("application/grpc", seq.initialHeaders().get("content-type"));
            assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), decodeOneGrpcMessage(seq.body.toByteArray()));
            assertEquals("0", seq.trailers().get("grpc-status"));
        }
    }

    // ------------------------------------------------------------------
    // 1b. A gRPC call whose header list is past SETTINGS_MAX_HEADER_LIST_SIZE
    //     gets HTTP 431 before routing (CHAPPE-032); the connection lives on.
    // ------------------------------------------------------------------
    @Test
    void aGrpcCallOverTheHeaderListLimitGets431WithoutReachingItsHandler() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        startServer("/echo", call -> {
            calls.incrementAndGet();
            call.send(call.receive());
            call.complete(GrpcStatus.OK, "");
        });

        try (var h2 = H2TestConnection.open(port)) {
            String[] grpc = {"content-type", "application/grpc", "te", "trailers"};
            h2.headers(
                    1,
                    true,
                    H2TestConnection.concat(
                            H2TestConnection.requestHeaders("POST", "/echo", grpc),
                            H2TestConnection.literalWithoutIndexing("x-big", "a".repeat(12 * 1_024))));
            h2.flush();
            assertEquals(new H2TestConnection.Reply("431", ""), h2.reply(1));
            assertEquals(0, calls.get(), "the gRPC handler must not see the oversized call");

            h2.headers(3, false, H2TestConnection.requestHeaders("POST", "/echo", grpc));
            h2.data(3, true, GrpcFrameWriter.encode("hi".getBytes(StandardCharsets.UTF_8)));
            h2.flush();
            assertEquals("200", h2.reply(3).status());
            assertEquals(1, calls.get());
        }
    }

    // ------------------------------------------------------------------
    // 1c. A call whose request HEADERS carry END_STREAM has no message: its
    //     handler's receive() returns null at once, and the call is answered.
    // ------------------------------------------------------------------
    @Test
    void aCallWhoseHeadersEndTheRequestReadsNoMessageAndIsAnswered() throws Exception {
        var received = new AtomicReference<String>("not read");
        startServer("/empty", call -> {
            byte[] message = call.receive();
            received.set(message == null ? "end of stream" : "a message");
            call.complete(GrpcStatus.INVALID_ARGUMENT, "no request message");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            // HEADERS with END_STREAM and no DATA frame: legal HTTP/2, an empty request.
            sendGrpcRequestHeaders(out, 1, "/empty", true);
            out.flush();
            var seq = readUntilEndStream(in, 1);

            assertEquals("end of stream", received.get());
            assertEquals(
                    Integer.toString(GrpcStatus.INVALID_ARGUMENT),
                    seq.trailers().get("grpc-status"),
                    seq.trailers().toString());
        }
    }

    // ------------------------------------------------------------------
    // 2. Server-streaming: 1 in -> N out -> trailers OK
    // ------------------------------------------------------------------
    @Test
    void serverStreaming() throws Exception {
        startServer("/stream", call -> {
            call.receive(); // ignore
            for (int i = 0; i < 3; i++) {
                call.send(("msg-" + i).getBytes(StandardCharsets.UTF_8));
            }
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            sendGrpcRequest(out, 1, "/stream", true, GrpcFrameWriter.encode(new byte[] {0x42}));
            var seq = readUntilEndStream(in, 1);

            var msgs = decodeGrpcMessages(seq.body.toByteArray());
            assertEquals(3, msgs.size());
            for (int i = 0; i < 3; i++) {
                assertArrayEquals(("msg-" + i).getBytes(StandardCharsets.UTF_8), msgs.get(i));
            }
            assertEquals("0", seq.trailers().get("grpc-status"));
        }
    }

    // ------------------------------------------------------------------
    // 3. Client-streaming: N in (END_STREAM) -> 1 out -> trailers OK
    // ------------------------------------------------------------------
    @Test
    void clientStreaming() throws Exception {
        startServer("/collect", call -> {
            int total = 0;
            byte[] msg;
            while ((msg = call.receive()) != null) {
                total += msg.length;
            }
            call.send(("total=" + total).getBytes(StandardCharsets.UTF_8));
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            // HEADERS without END_STREAM
            sendGrpcRequestHeaders(out, 1, "/collect", false);
            // 3 DATA frames without END_STREAM
            writeFrame(out, TYPE_DATA, 0, 1, GrpcFrameWriter.encode("aaa".getBytes(StandardCharsets.UTF_8)));
            writeFrame(out, TYPE_DATA, 0, 1, GrpcFrameWriter.encode("bbbb".getBytes(StandardCharsets.UTF_8)));
            writeFrame(
                    out, TYPE_DATA, FLAG_END_STREAM, 1, GrpcFrameWriter.encode("cc".getBytes(StandardCharsets.UTF_8)));
            out.flush();

            var seq = readUntilEndStream(in, 1);
            var msgs = decodeGrpcMessages(seq.body.toByteArray());
            assertEquals(1, msgs.size());
            assertArrayEquals("total=9".getBytes(StandardCharsets.UTF_8), msgs.get(0));
            assertEquals("0", seq.trailers().get("grpc-status"));
        }
    }

    // ------------------------------------------------------------------
    // 4. Bidi-streaming: 3 in / 3 out alternating
    //    Send 3 DATA frames then END_STREAM. Handler echoes each message.
    // ------------------------------------------------------------------
    @Test
    void bidiStreaming() throws Exception {
        startServer("/bidi", call -> {
            byte[] msg;
            while ((msg = call.receive()) != null) {
                call.send(msg);
            }
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            sendGrpcRequestHeaders(out, 1, "/bidi", false);
            writeFrame(out, TYPE_DATA, 0, 1, GrpcFrameWriter.encode("one".getBytes(StandardCharsets.UTF_8)));
            writeFrame(out, TYPE_DATA, 0, 1, GrpcFrameWriter.encode("two".getBytes(StandardCharsets.UTF_8)));
            writeFrame(
                    out,
                    TYPE_DATA,
                    FLAG_END_STREAM,
                    1,
                    GrpcFrameWriter.encode("three".getBytes(StandardCharsets.UTF_8)));
            out.flush();

            var seq = readUntilEndStream(in, 1);
            var msgs = decodeGrpcMessages(seq.body.toByteArray());
            assertEquals(
                    List.of("one", "two", "three"),
                    msgs.stream()
                            .map(b -> new String(b, StandardCharsets.UTF_8))
                            .toList());
            assertEquals("0", seq.trailers().get("grpc-status"));
        }
    }

    // ------------------------------------------------------------------
    // 5. Handler error: status != OK with grpc-message
    // ------------------------------------------------------------------
    @Test
    void handlerReturnsError() throws Exception {
        startServer("/err", call -> {
            call.receive();
            call.send(new byte[] {1, 2, 3});
            call.complete(GrpcStatus.INTERNAL, "kaboom");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            sendGrpcRequest(out, 1, "/err", true, GrpcFrameWriter.encode(new byte[] {0}));
            var seq = readUntilEndStream(in, 1);

            assertEquals("13", seq.trailers().get("grpc-status"));
            assertEquals("kaboom", seq.trailers().get("grpc-message"));
        }
    }

    // ------------------------------------------------------------------
    // 5b. A handler that throws ends the call INTERNAL, an exception as a class
    //     that does not link: the call is never left open (CHAPPE-054)
    // ------------------------------------------------------------------
    @Test
    void handlerThrowingAnExceptionEndsTheCallInternal() throws Exception {
        assertHandlerFailureEndsTheCallInternal(new IllegalStateException("grpc-exception"));
    }

    @Test
    void handlerThrowingALinkageErrorEndsTheCallInternal() throws Exception {
        assertHandlerFailureEndsTheCallInternal(new NoSuchMethodError("grpc-linkage"));
    }

    private void assertHandlerFailureEndsTheCallInternal(Throwable failure) throws Exception {
        startServer("/fail", call -> {
            call.receive();
            switch (failure) {
                case RuntimeException e -> throw e;
                case Error e -> throw e;
                default -> throw new AssertionError(failure);
            }
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            sendGrpcRequest(out, 1, "/fail", true, GrpcFrameWriter.encode(new byte[] {0}));
            var seq = readUntilEndStream(in, 1);

            assertEquals("13", seq.trailers().get("grpc-status"));
            // The exception's own message stays on the server (BUG-20261210-3).
            assertEquals("internal error", seq.trailers().get("grpc-message"));
        }
    }

    // ------------------------------------------------------------------
    // 6. Trailers-Only: immediate error, a single HEADERS frame with END_STREAM
    // ------------------------------------------------------------------
    @Test
    void trailersOnlyResponse() throws Exception {
        startServer("/deny", call -> call.complete(GrpcStatus.PERMISSION_DENIED, "no way"));

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            sendGrpcRequest(out, 1, "/deny", true, GrpcFrameWriter.encode(new byte[0]));
            var seq = readUntilEndStream(in, 1);

            // Single HEADERS frame (initial = trailers), no DATA.
            assertEquals(1, seq.headers.size(), "trailers-only must produce ONE HEADERS frame");
            assertEquals(0, seq.body.size(), "no DATA frame expected");
            var h = seq.headers.get(0);
            assertEquals("200", h.get(":status"));
            assertEquals("application/grpc", h.get("content-type"));
            assertEquals("7", h.get("grpc-status"));
            assertEquals("no way", h.get("grpc-message"));
        }
    }

    // ------------------------------------------------------------------
    // 7a. grpc-timeout: handler exceeds deadline -> DEADLINE_EXCEEDED (4) trailers
    //     Watchdog must interrupt receive() and emit trailers
    //     well before the handler finishes sleeping.
    // ------------------------------------------------------------------
    @Test
    void deadlineExceededViaGrpcTimeout() throws Exception {
        startServer("/slow", call -> {
            try {
                // blocks, never released: much longer than the 200ms deadline, the watchdog interrupts it
                new CountDownLatch(1).await(5, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                // cancel via watchdog -> ignore InterruptedException, handler exits
            }
            // Intentionally no complete(): watchdog already did it.
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            long t0 = System.nanoTime();
            sendGrpcRequestHeadersWithTimeout(out, 1, "/slow", false, "200m");
            writeFrame(
                    out, TYPE_DATA, FLAG_END_STREAM, 1, GrpcFrameWriter.encode("x".getBytes(StandardCharsets.UTF_8)));
            out.flush();
            var seq = readUntilEndStream(in, 1);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

            assertEquals("4", seq.trailers().get("grpc-status"), "grpc-status must be DEADLINE_EXCEEDED (4)");
            assertEquals("deadline exceeded", seq.trailers().get("grpc-message"));
            assertTrue(elapsedMs < 2_000, "trailers should arrive well before 2s (actual=" + elapsedMs + "ms)");
        }
    }

    // ------------------------------------------------------------------
    // 7b. grpc-timeout respected: handler finishes before deadline -> OK (0)
    //     Verifies watchdog is interrupted cleanly and does not overwrite
    //     the handler OK status.
    // ------------------------------------------------------------------
    @Test
    void deadlineRespectedReturnsOk() throws Exception {
        var observedDeadline = new AtomicReference<String>();
        startServer("/fast", call -> {
            observedDeadline.set(call.deadline().map(d -> d.toMillis() + "ms").orElse("<none>"));
            byte[] req = call.receive();
            call.send(req);
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            sendGrpcRequestHeadersWithTimeout(out, 1, "/fast", false, "10S");
            writeFrame(
                    out, TYPE_DATA, FLAG_END_STREAM, 1, GrpcFrameWriter.encode("hi".getBytes(StandardCharsets.UTF_8)));
            out.flush();
            var seq = readUntilEndStream(in, 1);

            assertEquals("0", seq.trailers().get("grpc-status"));
            assertArrayEquals("hi".getBytes(StandardCharsets.UTF_8), decodeOneGrpcMessage(seq.body.toByteArray()));
            // Handler must have seen a non-empty deadline.
            assertNotNull(observedDeadline.get());
            assertNotEquals(
                    "<none>", observedDeadline.get(), "handler must observe the deadline propagated by the client");
        }
    }

    // ------------------------------------------------------------------
    // 7c. grpc-encoding: gzip — automatic request decompression
    //     Client sends a gzipped message with compressed=1 in prefix
    //     and grpc-encoding: gzip header. Handler must receive
    //     decompressed bytes without extra work.
    // ------------------------------------------------------------------
    @Test
    void gzipRequestDecodedAutomatically() throws Exception {
        var observedPayload = new AtomicReference<byte[]>();
        startServer("/gz-in", call -> {
            observedPayload.set(call.receive());
            call.send(new byte[] {0});
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            byte[] plaintext =
                    "the-quick-brown-fox-jumps-over-the-lazy-dog".repeat(20).getBytes(StandardCharsets.UTF_8);
            byte[] gz = gzipBytes(plaintext);
            byte[] framed = GrpcFrameWriter.encode(gz, true);

            sendGrpcRequestHeadersWithEncoding(out, 1, "/gz-in", false, "gzip");
            writeFrame(out, TYPE_DATA, FLAG_END_STREAM, 1, framed);
            out.flush();
            readUntilEndStream(in, 1);

            assertArrayEquals(plaintext, observedPayload.get(), "handler must receive decompressed payload");
        }
    }

    // ------------------------------------------------------------------
    // 7d. useResponseEncoding("gzip") — automatic response compression
    //     Handler opts in to gzip, client must receive prefix
    //     compressed=1 + grpc-encoding: gzip header and be able to decompress.
    // ------------------------------------------------------------------
    @Test
    void serverCompressesResponseWhenConfigured() throws Exception {
        byte[] body = "compress-me-many-times-".repeat(50).getBytes(StandardCharsets.UTF_8);
        startServer("/gz-out", call -> {
            call.useResponseEncoding("gzip");
            call.receive();
            call.send(body);
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            sendGrpcRequest(out, 1, "/gz-out", true, GrpcFrameWriter.encode(new byte[] {0}));
            var seq = readUntilEndStream(in, 1);

            // Initial headers announce grpc-encoding: gzip
            assertEquals(
                    "gzip",
                    seq.initialHeaders().get("grpc-encoding"),
                    "response headers must contain grpc-encoding: gzip");
            // Prefix must have compressed=1, payload is gzipped
            byte[] raw = seq.body.toByteArray();
            assertEquals(1, raw[0], "prefix must have compressed=1");
            int len = ((raw[1] & 0xFF) << 24) | ((raw[2] & 0xFF) << 16) | ((raw[3] & 0xFF) << 8) | (raw[4] & 0xFF);
            byte[] gzipped = java.util.Arrays.copyOfRange(raw, 5, 5 + len);
            assertArrayEquals(body, gunzipBytes(gzipped), "payload must be decompressible and equal to the sent body");
        }
    }

    // ------------------------------------------------------------------
    // 7e. Unknown request codec -> trailers-only grpc-status: 12 UNIMPLEMENTED
    //     gRPC RFC "Compression": if server cannot decode
    //     grpc-encoding announced by client, it MUST return UNIMPLEMENTED.
    // ------------------------------------------------------------------
    @Test
    void unknownRequestEncodingReturnsUnimplemented() throws Exception {
        startServer("/no-snappy", call -> {
            // Should never be called — transport layer stops before handler.
            call.send(new byte[] {0});
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            sendGrpcRequestHeadersWithEncoding(out, 1, "/no-snappy", false, "snappy");
            writeFrame(out, TYPE_DATA, FLAG_END_STREAM, 1, GrpcFrameWriter.encode(new byte[] {1, 2, 3}));
            out.flush();
            var seq = readUntilEndStream(in, 1);

            // Trailers-only: a single HEADERS frame with grpc-status=12
            assertEquals(
                    1, seq.headers.size(), "UNIMPLEMENTED must produce a trailers-only response (1 HEADERS frame)");
            var h = seq.headers.get(0);
            assertEquals("12", h.get("grpc-status"));
            assertTrue(
                    h.get("grpc-message").contains("snappy"),
                    "grpc-message must mention the rejected codec, got " + h.get("grpc-message"));
        }
    }

    // ------------------------------------------------------------------
    // 7f. grpc-accept-encoding advertised by default
    //     Any normal response (without opt-in compression) must advertise
    //     that server can decode gzip in addition to identity.
    // ------------------------------------------------------------------
    @Test
    void acceptEncodingAdvertisedByDefault() throws Exception {
        startServer("/plain", call -> {
            call.receive();
            call.send(new byte[] {0x42});
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());

            sendGrpcRequest(out, 1, "/plain", true, GrpcFrameWriter.encode(new byte[] {0}));
            var seq = readUntilEndStream(in, 1);

            String accept = seq.initialHeaders().get("grpc-accept-encoding");
            assertNotNull(accept, "grpc-accept-encoding must be present");
            assertTrue(accept.contains("gzip"), "grpc-accept-encoding must advertise gzip, got " + accept);
            assertTrue(accept.contains("identity"), "grpc-accept-encoding must advertise identity, got " + accept);
        }
    }

    // ------------------------------------------------------------------
    // 7g. Message size limit (BUG-20261203-21): it applies to the inflated
    //     message too, and a message past it is RESOURCE_EXHAUSTED.
    // ------------------------------------------------------------------
    @Test
    void aGzipMessageInflatingPastTheLimitIsResourceExhausted() throws Exception {
        var delivered = new AtomicReference<byte[]>();
        var status = statusOfGzipMessage(delivered, gzipBytes(new byte[MAX_MESSAGE + 1]));

        assertEquals("8", status.get("grpc-status"));
        assertTrue(
                status.get("grpc-message").contains(Integer.toString(MAX_MESSAGE)),
                "grpc-message must name the limit, got " + status.get("grpc-message"));
        assertNull(delivered.get(), "the handler must not receive the oversized message");
    }

    @Test
    void aGzipMessageInflatingToTheLimitIsDelivered() throws Exception {
        var delivered = new AtomicReference<byte[]>();
        var status = statusOfGzipMessage(delivered, gzipBytes(new byte[MAX_MESSAGE]));

        assertEquals("0", status.get("grpc-status"));
        assertEquals(MAX_MESSAGE, delivered.get().length);
    }

    /**
     * The stream lacks its end: a server that inflates the whole message before it measures it fails on
     * the truncation (INTERNAL), one that stops at the limit never gets that far.
     */
    @Test
    void inflationStopsAtTheLimit() throws Exception {
        byte[] gz = gzipBytes(new byte[2 * MAX_MESSAGE]);
        var status = statusOfGzipMessage(new AtomicReference<>(), java.util.Arrays.copyOf(gz, gz.length - 100));

        assertEquals("8", status.get("grpc-status"), "got " + status.get("grpc-message"));
    }

    @Test
    void aMessageDeclaredPastTheLimitIsResourceExhausted() throws Exception {
        startServer("/big", GrpcCall::receive);
        byte[] prefix =
                ByteBuffer.allocate(5).put((byte) 0).putInt(MAX_MESSAGE + 1).array();

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var out = new DataOutputStream(socket.getOutputStream());
            sendGrpcRequest(out, 1, "/big", true, prefix);
            var seq = readUntilEndStream(new DataInputStream(socket.getInputStream()), 1);

            assertEquals("8", seq.trailers().get("grpc-status"));
        }
    }

    /** A message follows the one that inflates past the limit: it must not be delivered either. */
    @Test
    void aHandlerCatchingTheOversizedMessageCannotReportSuccess() throws Exception {
        var body = new ByteArrayOutputStream();
        body.write(GrpcFrameWriter.encode(gzipBytes(new byte[MAX_MESSAGE + 1]), true));
        body.write(GrpcFrameWriter.encode("next".getBytes(StandardCharsets.UTF_8)));

        assertNothingReadAfterTheRefusal("gzip", body.toByteArray());
    }

    /** The payload of a message declared past the limit is never parsed as frames of its own. */
    @Test
    void nothingIsReadFromInsideAMessageDeclaredPastTheLimit() throws Exception {
        var body = new ByteArrayOutputStream();
        body.write(ByteBuffer.allocate(5).put((byte) 0).putInt(MAX_MESSAGE + 1).array());
        body.write(GrpcFrameWriter.encode("hidden".getBytes(StandardCharsets.UTF_8)));

        assertNothingReadAfterTheRefusal("identity", body.toByteArray());
    }

    @Test
    void theReaderBoundsWhateverItsDecompressorReturns() {
        var reader = new GrpcFrameReader(16, compressed -> new byte[17]);
        var frame = new ByteArrayInputStream(GrpcFrameWriter.encode(new byte[] {1}, true));

        var refusal = assertThrows(GrpcFrameException.class, () -> reader.readMessage(frame));

        assertEquals("gRPC message exceeds the max size of 16 bytes", refusal.getMessage());
    }

    // ------------------------------------------------------------------
    // 7h. gzip members: a message may hold several (RFC 1952 §2.2), but a
    //     long run of empty ones is refused before it exhausts the stack.
    // ------------------------------------------------------------------
    @Test
    void aGzipMessageOfSeveralMembersIsDelivered() throws Exception {
        var members = new ByteArrayOutputStream();
        for (int i = 0; i < 32; i++) members.write(gzipBytes(new byte[0]));
        for (int i = 0; i < 200; i++) members.write(gzipBytes(new byte[] {'a'}));
        var delivered = new AtomicReference<byte[]>();

        var status = statusOfGzipMessage(delivered, members.toByteArray());

        assertEquals("0", status.get("grpc-status"), "got " + status.get("grpc-message"));
        assertEquals("a".repeat(200), new String(delivered.get(), StandardCharsets.US_ASCII));
    }

    @Test
    void aLongRunOfEmptyGzipMembersIsRefused() throws Exception {
        var members = new ByteArrayOutputStream();
        for (int i = 0; i < 700; i++) members.write(gzipBytes(new byte[0]));

        var status = statusOfGzipMessage(new AtomicReference<>(), members.toByteArray());

        assertEquals("13", status.get("grpc-status"));
        assertTrue(
                String.valueOf(status.get("grpc-message")).contains("empty gzip members"),
                "got " + status.get("grpc-message"));
    }

    // ------------------------------------------------------------------
    // 7i. Inflated bytes per connection (BUG-20261204-04): the messages
    //     the handlers of one connection hold at once share a budget.
    // ------------------------------------------------------------------

    /**
     * Each call of a round reads one gzip message of 4 KiB that inflates to the maximum size, and holds it
     * until every call of the round has read: past the budget of the connection, a message is refused with
     * {@code RESOURCE_EXHAUSTED}. Each later round on the same connection finds the whole budget again,
     * whether the handlers of the round before threw, returned, or had their message refused.
     */
    @Test
    void theMessagesHeldAtOnceOnAConnectionShareABudget() throws Exception {
        var round = new AtomicReference<CountDownLatch>();
        startServer("/hold", call -> {
            var allRead = round.get();
            byte[] held;
            try {
                held = call.receive();
            } finally {
                allRead.countDown();
            }
            if (!allRead.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("a call of the round never read its message");
            }
            if ("throw".equals(call.metadata().firstOrNull("x-then"))) {
                throw new IllegalStateException("dropped a message of " + held.length + " bytes");
            }
        });
        byte[] message = GrpcFrameWriter.encode(gzipBytes(new byte[MAX_MESSAGE]), true);

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var calls = new CallsOnOneConnection(socket);

            round.set(new CountDownLatch(HELD_AT_ONCE + 1));
            var first = calls.send(HELD_AT_ONCE + 1, "throw", message);
            assertEquals(HELD_AT_ONCE, Collections.frequency(first.values(), "13"), "grpc-status by stream " + first);
            assertEquals(1, Collections.frequency(first.values(), "8"), "grpc-status by stream " + first);

            for (int i = 0; i < 2; i++) {
                round.set(new CountDownLatch(HELD_AT_ONCE));
                var next = calls.send(HELD_AT_ONCE, "return", message);
                assertEquals(
                        HELD_AT_ONCE,
                        Collections.frequency(next.values(), "0"),
                        "round " + (i + 2) + ", grpc-status by stream " + next);
            }
        }
    }

    /** One call streams far more than the budget: each read gives back the share of the message before. */
    @Test
    void aCallStreamingMoreThanTheBudgetIsServed() throws Exception {
        int messages = HELD_AT_ONCE + 4;
        var received = new AtomicInteger();
        startServer("/gz-stream", call -> {
            while (call.receive() != null) received.incrementAndGet();
        });
        byte[] message = GrpcFrameWriter.encode(gzipBytes(new byte[MAX_MESSAGE]), true);

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var out = new DataOutputStream(socket.getOutputStream());
            sendGrpcRequestHeadersWithEncoding(out, 1, "/gz-stream", false, "gzip");
            for (int i = 1; i <= messages; i++) {
                writeFrame(out, TYPE_DATA, i == messages ? FLAG_END_STREAM : 0, 1, message);
            }
            out.flush();
            var trailers = readUntilEndStream(new DataInputStream(socket.getInputStream()), 1)
                    .trailers();

            assertEquals("0", trailers.get("grpc-status"), "got " + trailers.get("grpc-message"));
            assertEquals(messages, received.get());
        }
    }

    /**
     * Rounds of gzip calls on one connection, each call a single message; one HPACK decoder follows every
     * header block of the connection, in order.
     */
    private static final class CallsOnOneConnection {

        private final DataOutputStream out;
        private final DataInputStream in;
        private final HpackDecoder decoder = new HpackDecoder(4096, 64 * 1024);
        private int nextStreamId = 1;

        CallsOnOneConnection(Socket socket) throws IOException {
            this.out = new DataOutputStream(socket.getOutputStream());
            this.in = new DataInputStream(socket.getInputStream());
        }

        /**
         * Sends {@code calls} calls to {@code /hold} with {@code x-then: then}, and returns the final
         * {@code grpc-status} of each, by stream id ({@code RST_STREAM} for a stream the server reset).
         */
        Map<Integer, String> send(int calls, String then, byte[] body) throws IOException {
            var open = new HashSet<Integer>();
            for (int i = 0; i < calls; i++) {
                int streamId = nextStreamId;
                nextStreamId += 2;
                var block = new ByteArrayOutputStream();
                writeLiteral(block, ":method", "POST");
                writeLiteral(block, ":scheme", "http");
                writeLiteral(block, ":authority", "127.0.0.1");
                writeLiteral(block, ":path", "/hold");
                writeLiteral(block, "content-type", "application/grpc");
                writeLiteral(block, "te", "trailers");
                writeLiteral(block, "grpc-encoding", "gzip");
                writeLiteral(block, "x-then", then);
                writeFrame(out, TYPE_HEADERS, FLAG_END_HEADERS, streamId, block.toByteArray());
                writeFrame(out, TYPE_DATA, FLAG_END_STREAM, streamId, body);
                open.add(streamId);
            }
            out.flush();
            var statuses = new TreeMap<Integer, String>();
            while (!open.isEmpty()) {
                var frame = readFrame(in);
                if (frame.type == TYPE_HEADERS) {
                    var fields = new LinkedHashMap<String, String>();
                    try {
                        decoder.decode(ByteBuffer.wrap(frame.payload), fields::put);
                    } catch (Exception e) {
                        throw new IOException("HPACK decode failed", e);
                    }
                    if ((frame.flags & FLAG_END_STREAM) != 0 && open.remove(frame.streamId)) {
                        statuses.put(frame.streamId, fields.get("grpc-status"));
                    }
                } else if (frame.type == TYPE_RST_STREAM && open.remove(frame.streamId)) {
                    statuses.put(frame.streamId, "RST_STREAM");
                }
            }
            return statuses;
        }
    }

    /**
     * Sends {@code body} to a handler that catches the refusal of its first read, reads again, and
     * then reports success: the second read must fail too, and the call stay RESOURCE_EXHAUSTED.
     */
    private void assertNothingReadAfterTheRefusal(String encoding, byte[] body) throws Exception {
        var secondRead = new CompletableFuture<byte[]>();
        startServer("/swallow", call -> {
            try {
                call.receive();
            } catch (IOException _) {
                // the call has already failed
            }
            try {
                secondRead.complete(call.receive());
            } catch (IOException e) {
                secondRead.completeExceptionally(e);
            }
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var out = new DataOutputStream(socket.getOutputStream());
            sendGrpcRequestHeadersWithEncoding(out, 1, "/swallow", false, encoding);
            writeFrame(out, TYPE_DATA, FLAG_END_STREAM, 1, body);
            out.flush();
            var seq = readUntilEndStream(new DataInputStream(socket.getInputStream()), 1);

            assertEquals("8", seq.trailers().get("grpc-status"));
            var failure = assertThrows(ExecutionException.class, () -> secondRead.get(5, TimeUnit.SECONDS));
            assertInstanceOf(GrpcFrameException.class, failure.getCause());
        }
    }

    /** Sends one gzip message to a handler that records it, and returns the call's trailers. */
    private Map<String, String> statusOfGzipMessage(AtomicReference<byte[]> delivered, byte[] gzipped)
            throws IOException {
        startServer("/gz-limit", call -> {
            delivered.set(call.receive());
            call.complete(GrpcStatus.OK, "");
        });

        try (var socket = new Socket()) {
            connectAndHandshake(socket);
            var out = new DataOutputStream(socket.getOutputStream());
            sendGrpcRequestHeadersWithEncoding(out, 1, "/gz-limit", false, "gzip");
            writeFrame(out, TYPE_DATA, FLAG_END_STREAM, 1, GrpcFrameWriter.encode(gzipped, true));
            out.flush();
            return readUntilEndStream(new DataInputStream(socket.getInputStream()), 1)
                    .trailers();
        }
    }

    // ------------------------------------------------------------------
    // 8. HTTP/1.1 rejection -> 505 HTTP Version Not Supported
    // ------------------------------------------------------------------
    @Test
    void rejectHttp11With505() throws Exception {
        startServer("/svc", call -> call.complete(GrpcStatus.OK, ""));

        // HTTP/1.1 HttpClient on this port
        var client =
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/svc"))
                .header("content-type", "application/grpc")
                .POST(HttpRequest.BodyPublishers.ofByteArray(GrpcFrameWriter.encode(new byte[0])))
                .build();
        var resp = client.send(req, HttpResponse.BodyHandlers.discarding());
        assertEquals(505, resp.statusCode());
    }

    // ==================================================================
    // Helpers: minimal server + H2 client
    // ==================================================================

    private void startServer(String path, GrpcHandler handler) {
        var router = Router.builder().add(GrpcRoutes.grpc(path, handler)).build();
        server = Server.builder().port(0).handler(router).build();
        server.start();
        port = server.port();
    }

    private void connectAndHandshake(Socket socket) throws IOException {
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
        socket.setSoTimeout(5000);
        var in = new DataInputStream(socket.getInputStream());
        var out = new DataOutputStream(socket.getOutputStream());
        out.write(H2_PREFACE);
        writeFrame(out, TYPE_SETTINGS, 0, 0, new byte[0]);
        out.flush();
        // Read server SETTINGS + SETTINGS ACK (2 control frames expected)
        for (int i = 0; i < 2; i++) readFrame(in);
        writeFrame(out, TYPE_SETTINGS, FLAG_ACK, 0, new byte[0]);
        out.flush();
    }

    private static void sendGrpcRequest(DataOutputStream out, int streamId, String path, boolean endStream, byte[] body)
            throws IOException {
        sendGrpcRequestHeaders(out, streamId, path, false);
        writeFrame(out, TYPE_DATA, endStream ? FLAG_END_STREAM : 0, streamId, body);
        out.flush();
    }

    private static void sendGrpcRequestHeadersWithTimeout(
            DataOutputStream out, int streamId, String path, boolean endStream, String timeout) throws IOException {
        var hb = new ByteArrayOutputStream();
        writeLiteral(hb, ":method", "POST");
        writeLiteral(hb, ":scheme", "http");
        writeLiteral(hb, ":authority", "127.0.0.1");
        writeLiteral(hb, ":path", path);
        writeLiteral(hb, "content-type", "application/grpc");
        writeLiteral(hb, "te", "trailers");
        writeLiteral(hb, "grpc-timeout", timeout);
        int flags = FLAG_END_HEADERS | (endStream ? FLAG_END_STREAM : 0);
        writeFrame(out, TYPE_HEADERS, flags, streamId, hb.toByteArray());
    }

    private static void sendGrpcRequestHeadersWithEncoding(
            DataOutputStream out, int streamId, String path, boolean endStream, String encoding) throws IOException {
        var hb = new ByteArrayOutputStream();
        writeLiteral(hb, ":method", "POST");
        writeLiteral(hb, ":scheme", "http");
        writeLiteral(hb, ":authority", "127.0.0.1");
        writeLiteral(hb, ":path", path);
        writeLiteral(hb, "content-type", "application/grpc");
        writeLiteral(hb, "te", "trailers");
        writeLiteral(hb, "grpc-encoding", encoding);
        int flags = FLAG_END_HEADERS | (endStream ? FLAG_END_STREAM : 0);
        writeFrame(out, TYPE_HEADERS, flags, streamId, hb.toByteArray());
    }

    private static byte[] gzipBytes(byte[] in) throws IOException {
        var baos = new java.io.ByteArrayOutputStream();
        try (var gz = new java.util.zip.GZIPOutputStream(baos)) {
            gz.write(in);
        }
        return baos.toByteArray();
    }

    private static byte[] gunzipBytes(byte[] in) throws IOException {
        try (var gz = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(in))) {
            return gz.readAllBytes();
        }
    }

    private static void sendGrpcRequestHeaders(DataOutputStream out, int streamId, String path, boolean endStream)
            throws IOException {
        var hb = new ByteArrayOutputStream();
        writeLiteral(hb, ":method", "POST");
        writeLiteral(hb, ":scheme", "http");
        writeLiteral(hb, ":authority", "127.0.0.1");
        writeLiteral(hb, ":path", path);
        writeLiteral(hb, "content-type", "application/grpc");
        writeLiteral(hb, "te", "trailers");
        int flags = FLAG_END_HEADERS | (endStream ? FLAG_END_STREAM : 0);
        writeFrame(out, TYPE_HEADERS, flags, streamId, hb.toByteArray());
    }

    private static void writeFrame(DataOutputStream out, int type, int flags, int streamId, byte[] payload)
            throws IOException {
        int len = payload.length;
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write(type & 0xFF);
        out.write(flags & 0xFF);
        out.writeInt(streamId & 0x7FFFFFFF);
        out.write(payload);
    }

    private static final class Frame {
        final int type;
        final int flags;
        final int streamId;
        final byte[] payload;

        Frame(int type, int flags, int streamId, byte[] payload) {
            this.type = type;
            this.flags = flags;
            this.streamId = streamId;
            this.payload = payload;
        }
    }

    private static Frame readFrame(DataInputStream in) throws IOException {
        int b0 = in.readUnsignedByte();
        int b1 = in.readUnsignedByte();
        int b2 = in.readUnsignedByte();
        int len = (b0 << 16) | (b1 << 8) | b2;
        int type = in.readUnsignedByte();
        int flags = in.readUnsignedByte();
        int streamId = in.readInt() & 0x7FFFFFFF;
        byte[] payload = in.readNBytes(len);
        return new Frame(type, flags, streamId, payload);
    }

    private static void writeLiteral(ByteArrayOutputStream out, String name, String value) {
        out.write(0x00);
        writeStr(out, name);
        writeStr(out, value);
    }

    private static void writeStr(ByteArrayOutputStream out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
        int mask = 0x7F;
        if (bytes.length < mask) {
            out.write(bytes.length);
        } else {
            out.write(mask);
            int v = bytes.length - mask;
            while (v >= 128) {
                out.write((v & 0x7F) | 0x80);
                v >>= 7;
            }
            out.write(v);
        }
        out.write(bytes, 0, bytes.length);
    }

    private static final class ResponseSequence {
        final java.util.List<Map<String, String>> headers = new java.util.ArrayList<>();
        final ByteArrayOutputStream body = new ByteArrayOutputStream();

        Map<String, String> initialHeaders() {
            return headers.get(0);
        }

        Map<String, String> trailers() {
            return headers.get(headers.size() - 1);
        }
    }

    private static ResponseSequence readUntilEndStream(DataInputStream in, int streamId) throws IOException {
        var seq = new ResponseSequence();
        var decoder = new HpackDecoder(4096, 64 * 1024);
        while (true) {
            var f = readFrame(in);
            if (f.streamId == 0) continue;
            if (f.streamId != streamId) continue;
            if (f.type == TYPE_HEADERS) {
                var map = new LinkedHashMap<String, String>();
                try {
                    decoder.decode(ByteBuffer.wrap(f.payload), map::put);
                } catch (Exception e) {
                    throw new IOException("HPACK decode failed", e);
                }
                seq.headers.add(map);
                if ((f.flags & FLAG_END_STREAM) != 0) return seq;
            } else if (f.type == TYPE_DATA) {
                seq.body.write(f.payload);
                if ((f.flags & FLAG_END_STREAM) != 0) return seq;
            }
        }
    }

    /** Decoding of the gRPC payload (5-byte prefix + payload, possibly repeated). */
    private static java.util.List<byte[]> decodeGrpcMessages(byte[] data) {
        var out = new java.util.ArrayList<byte[]>();
        int i = 0;
        while (i + 5 <= data.length) {
            int len = ((data[i + 1] & 0xFF) << 24)
                    | ((data[i + 2] & 0xFF) << 16)
                    | ((data[i + 3] & 0xFF) << 8)
                    | (data[i + 4] & 0xFF);
            byte[] payload = new byte[len];
            System.arraycopy(data, i + 5, payload, 0, len);
            out.add(payload);
            i += 5 + len;
        }
        return out;
    }

    private static byte[] decodeOneGrpcMessage(byte[] data) {
        var msgs = decodeGrpcMessages(data);
        assertEquals(1, msgs.size(), "expected exactly one gRPC message");
        return msgs.get(0);
    }

    /** Unused variable — the GET request is only used in rejectHttp11With505 and has no body. */
    @SuppressWarnings("unused")
    private static Object _unused(AtomicReference<?> ignored) {
        return null;
    }
}
