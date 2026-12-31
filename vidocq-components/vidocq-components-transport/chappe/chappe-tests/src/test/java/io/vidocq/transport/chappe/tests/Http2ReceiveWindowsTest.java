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

import static io.vidocq.transport.chappe.tests.H2TestConnection.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.Server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The HTTP/2 receive windows are configurable ({@code http2ConnectionWindow}, {@code http2StreamWindow}), 1 MiB and
 * 512 KiB by default: the server announces them, a client that honours them uploads without stalling, one that
 * overruns them is refused, and what a connection holds of bodies nobody reads stops at its connection window.
 */
@Timeout(120)
class Http2ReceiveWindowsTest {

    private static final int OLD_STREAM_WINDOW = 65_535;
    private static final int OLD_CONNECTION_WINDOW = 4 * 65_535;

    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch readSome = new CountDownLatch(1);
    private Server server;

    @AfterEach
    void tearDown() {
        release.countDown();
        if (server != null) server.stop();
    }

    private void start(int connectionWindow, int streamWindow, Duration readTimeout) {
        server = Server.builder()
                .port(0)
                .readTimeout(readTimeout)
                .http2ConnectionWindow(connectionWindow)
                .http2StreamWindow(streamWindow)
                .handler(this::handle)
                .build();
        server.start();
    }

    private void startDefaults() {
        server = Server.builder().port(0).handler(this::handle).build();
        server.start();
    }

    /** {@code /block} never reads; {@code /read} reads the whole body; {@code /read-100000} reads 100,000 bytes. */
    private Response handle(Request request) throws InterruptedException {
        try {
            return switch (request.path()) {
                case "/block" -> {
                    release.await(30, TimeUnit.SECONDS);
                    yield Response.ok("released");
                }
                case "/read" ->
                    Response.ok("read:" + request.body().asInputStream().readAllBytes().length);
                case "/read-100000" -> {
                    int read = request.body().asInputStream().readNBytes(100_000).length;
                    readSome.countDown();
                    release.await(30, TimeUnit.SECONDS);
                    yield Response.ok("read:" + read);
                }
                default -> Response.ok("pong");
            };
        } catch (IOException e) {
            return Response.ok("failed:" + e.getClass().getSimpleName());
        }
    }

    // --- what the server announces ---

    @Test
    void theDefaultsAreAnnouncedToTheClient() throws Exception {
        startDefaults();
        try (var h2 = H2TestConnection.open(server.port())) {
            assertEquals(524_288, h2.streamWindow(), "SETTINGS_INITIAL_WINDOW_SIZE");
            assertEquals(1_048_576, h2.connectionWindow(), "65,535 plus the WINDOW_UPDATE on stream 0");
        }
    }

    @Test
    void customValuesAreAnnouncedToTheClient() throws Exception {
        start(3_000_000, 1_500_000, Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            assertEquals(1_500_000, h2.streamWindow());
            assertEquals(3_000_000, h2.connectionWindow());
        }
    }

    /** The previous defaults, which an operator restores with these two values. */
    @Test
    void thePreviousDefaultsCanBeRestored() throws Exception {
        start(OLD_CONNECTION_WINDOW, OLD_STREAM_WINDOW, Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            assertEquals(OLD_STREAM_WINDOW, h2.streamWindow());
            assertEquals(OLD_CONNECTION_WINDOW, h2.connectionWindow());
        }
    }

    /** A connection window of the HTTP/2 default opens nothing: a WINDOW_UPDATE of 0 would be a protocol error. */
    @Test
    void aConnectionWindowOfTheHttp2DefaultSendsNoWindowUpdateOnStreamZero() throws Exception {
        start(65_535, 65_535, Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            assertEquals(65_535, h2.connectionWindow());
            assertEquals(65_535, h2.streamWindow());
            h2.headers(1, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals(new Reply("200", "pong"), h2.reply(1));
        }
    }

    // --- a client that honours the windows ---

    /** An upload four times the previous connection window goes through one stream, within the default windows. */
    @Test
    void anUploadLargerThanThePreviousConnectionWindowCompletesWithTheDefaults() throws Exception {
        startDefaults();
        try (var h2 = H2TestConnection.open(server.port())) {
            assertEquals(new Reply("200", "read:2097152"), upload(h2, 1, 2 * 1024 * 1024));
        }
    }

    @Test
    void anUploadCompletesWithTheMostSpecificWindows() throws Exception {
        start(65_535, 65_535, Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            assertEquals(new Reply("200", "read:600000"), upload(h2, 1, 600_000));
        }
    }

    @Test
    void anUploadCompletesWithWindowsOfSeveralMebibytes() throws Exception {
        start(8 * 1024 * 1024, 4 * 1024 * 1024, Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            assertEquals(new Reply("200", "read:3000000"), upload(h2, 1, 3_000_000));
        }
    }

    /** What an upload got: the response, and the bytes the server credited to the connection meanwhile. */
    private record Upload(Reply reply, long connectionCredit) {}

    /**
     * Sends {@code size} bytes on {@code streamId} like a client that honours the windows the server announced: it
     * sends what the stream and connection windows allow, waits for a WINDOW_UPDATE when they are spent (a {@code
     * SocketTimeoutException} here means the upload stalled), and returns the response.
     */
    private static Reply upload(H2TestConnection h2, int streamId, int size) throws IOException {
        return uploadCounting(h2, streamId, size).reply();
    }

    private static Upload uploadCounting(H2TestConnection h2, int streamId, int size) throws IOException {
        int streamWindow = h2.streamWindow();
        int connectionWindow = h2.connectionWindow();
        long credited = 0;
        int sent = 0;
        var body = new ByteArrayOutputStream();
        String status = null;
        h2.headers(streamId, false, requestHeaders("POST", "/read"));
        while (true) {
            int n = Math.min(Math.min(16_384, size - sent), Math.min(streamWindow, connectionWindow));
            if (n > 0) {
                sent += n;
                streamWindow -= n;
                connectionWindow -= n;
                h2.data(streamId, sent == size, new byte[n]);
                continue;
            }
            h2.flush();
            Frame f = h2.read();
            assertNotEquals(TYPE_GOAWAY, f.type(), "GOAWAY");
            assertNotEquals(TYPE_RST_STREAM, f.type(), "RST_STREAM");
            if (f.type() == TYPE_WINDOW_UPDATE && f.streamId() == 0) {
                connectionWindow += f.windowIncrement();
                credited += f.windowIncrement();
            } else if (f.type() == TYPE_WINDOW_UPDATE) {
                streamWindow += f.windowIncrement();
            } else if (f.type() == TYPE_HEADERS) {
                status = f.headers().get(":status");
            } else if (f.type() == TYPE_DATA) {
                body.writeBytes(f.payload());
            }
            if (f.endStream() && f.streamId() == streamId) {
                return new Upload(new Reply(status, body.toString(StandardCharsets.US_ASCII)), credited);
            }
        }
    }

    // --- a client that overruns them ---

    @Test
    void aClientOverrunningTheStreamWindowGetsAStreamError() throws Exception {
        startDefaults();
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, false, requestHeaders("POST", "/block"));
            sendBody(h2, 1, h2.streamWindow()); // the whole stream window, unread
            h2.data(1, false, new byte[1]); // one byte past it, within the connection window
            h2.flush();
            assertEquals(FLOW_CONTROL_ERROR, h2.await(TYPE_RST_STREAM, 1).errorCode());
            // The connection lives on.
            h2.headers(3, true, requestHeaders("GET", "/"));
            h2.flush();
            assertEquals(new Reply("200", "pong"), h2.reply(3));
        }
    }

    @Test
    void aClientOverrunningACustomStreamWindowGetsAStreamError() throws Exception {
        start(1_000_000, 100_000, Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, false, requestHeaders("POST", "/block"));
            sendBody(h2, 1, 100_000);
            h2.data(1, false, new byte[1]);
            h2.flush();
            assertEquals(FLOW_CONTROL_ERROR, h2.await(TYPE_RST_STREAM, 1).errorCode());
        }
    }

    @Test
    void aClientOverrunningTheConnectionWindowEndsTheConnection() throws Exception {
        startDefaults();
        try (var h2 = H2TestConnection.open(server.port())) {
            // Two streams of a whole stream window each: the 1 MiB connection window is spent.
            for (int id = 1; id <= 3; id += 2) {
                h2.headers(id, false, requestHeaders("POST", "/block"));
                sendBody(h2, id, h2.streamWindow());
            }
            h2.headers(5, false, requestHeaders("POST", "/block"));
            h2.data(5, false, new byte[1]); // past the connection window, within its own stream window
            h2.flush();
            assertEquals(FLOW_CONTROL_ERROR, awaitGoaway(h2));
        }
    }

    /**
     * What a connection holds of bodies nobody reads stops at its connection window, however many streams hold it:
     * eight streams of 25,000 bytes fill 200,000, and the next byte ends the connection.
     */
    @Test
    void unreadBodiesOfManyStreamsStopAtACustomConnectionWindow() throws Exception {
        start(200_000, 65_535, Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            assertEquals(200_000, h2.connectionWindow());
            for (int i = 0; i < 8; i++) {
                int id = 2 * i + 1;
                h2.headers(id, false, requestHeaders("POST", "/block"));
                sendBody(h2, id, 25_000);
            }
            h2.frame(TYPE_PING, 0, 0, new byte[8]);
            h2.flush();
            // Nothing of it is credited, the connection lives: its PING ACK follows, with no GOAWAY.
            for (Frame f = h2.read(); !isPingAck(f); f = h2.read()) {
                assertNotEquals(TYPE_GOAWAY, f.type(), "the connection ended within its window");
                assertFalse(f.type() == TYPE_WINDOW_UPDATE && f.streamId() == 0, "unread bytes were credited");
            }
            h2.headers(17, false, requestHeaders("POST", "/block"));
            h2.data(17, false, new byte[1]);
            h2.flush();
            assertEquals(FLOW_CONTROL_ERROR, awaitGoaway(h2));
        }
    }

    // --- what a stream that does not read costs the others ---

    /**
     * Two streams whose handlers do not read hold the default connection window (2 x 512 KiB = 1 MiB): the upload of a
     * third waits, its client having no connection window left to send on, then its read times out.
     */
    @Test
    void twoStreamsThatDoNotReadHoldTheWholeDefaultConnectionWindow() throws Exception {
        server = Server.builder()
                .port(0)
                .readTimeout(Duration.ofMillis(800))
                .handler(this::handle)
                .build();
        server.start();
        try (var h2 = H2TestConnection.open(server.port())) {
            for (int id = 1; id <= 3; id += 2) {
                h2.headers(id, false, requestHeaders("POST", "/block"));
                sendBody(h2, id, h2.streamWindow());
            }
            h2.headers(5, false, requestHeaders("POST", "/read"));
            h2.flush();
            // Its client may send nothing: the connection window is spent; its read times out
            assertEquals(new Reply("200", "failed:SocketTimeoutException"), h2.reply(5));
        }
    }

    // --- the credit thresholds follow the windows ---

    /**
     * The connection window is credited once an eighth of it is owed (128 KiB for the default 1 MiB), as before it
     * was once 32,767 bytes of its 262,140 were: a reader of 100,000 bytes brings no WINDOW_UPDATE on stream 0.
     */
    @Test
    void theConnectionWindowIsCreditedOnceAnEighthOfItIsOwed() throws Exception {
        startDefaults();
        try (var h2 = H2TestConnection.open(server.port())) {
            h2.headers(1, false, requestHeaders("POST", "/read-100000"));
            sendBody(h2, 1, 100_000);
            h2.flush();
            assertTrue(readSome.await(10, TimeUnit.SECONDS), "the handler read its 100,000 bytes");
            h2.frame(TYPE_PING, 0, 0, new byte[8]);
            h2.flush();
            for (Frame f = h2.read(); !isPingAck(f); f = h2.read()) {
                assertNotEquals(TYPE_GOAWAY, f.type(), "the connection ended");
                assertNotEquals(
                        TYPE_WINDOW_UPDATE, f.type(), "100,000 bytes read is under every threshold: " + f.streamId());
            }
        }
    }

    @Test
    void theConnectionWindowIsCreditedAsABodyOfSeveralWindowsIsRead() throws Exception {
        start(400_000, 200_000, Duration.ofSeconds(30));
        try (var h2 = H2TestConnection.open(server.port())) {
            // 1,000,000 bytes through a 400,000-byte connection window: the other 600,000 need credit
            var upload = uploadCounting(h2, 1, 1_000_000);
            assertEquals(new Reply("200", "read:1000000"), upload.reply());
            assertTrue(upload.connectionCredit() >= 600_000, "credited on stream 0: " + upload.connectionCredit());
        }
    }

    // --- helpers ---

    private static int awaitGoaway(H2TestConnection h2) throws IOException {
        Frame f = h2.read();
        while (f.type() != TYPE_GOAWAY) f = h2.read();
        return f.goawayErrorCode();
    }

    /** {@code bytes} of request body on {@code id}, in frames of at most 16,384 bytes (not flushed). */
    private static void sendBody(H2TestConnection h2, int id, int bytes) throws IOException {
        for (int left = bytes; left > 0; left -= 16_384) h2.data(id, false, new byte[Math.min(left, 16_384)]);
    }

    private static boolean isPingAck(Frame f) {
        return f.type() == TYPE_PING && (f.flags() & FLAG_ACK) != 0;
    }
}
