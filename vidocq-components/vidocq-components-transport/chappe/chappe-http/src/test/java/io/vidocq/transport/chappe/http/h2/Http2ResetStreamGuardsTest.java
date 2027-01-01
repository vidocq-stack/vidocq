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
package io.vidocq.transport.chappe.http.h2;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.ConnectionInfo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Interleavings no client can order, played directly on a connection whose wire is a byte array
 * (BUG-20261203-19): a stream reset before its handler thread runs, frames written on a stream
 * already reset, and a cancel while a sender is parked on the connection window.
 */
@Timeout(30)
class Http2ResetStreamGuardsTest {

    private static final int TYPE_DATA = 0x0;
    private static final int TYPE_HEADERS = 0x1;
    private static final int TYPE_RST_STREAM = 0x3;

    private final ByteArrayOutputStream wire = new ByteArrayOutputStream();
    private final AtomicInteger handled = new AtomicInteger();
    private final Http2Connection connection = new Http2Connection(
            Channels.newChannel(new ByteArrayInputStream(new byte[0])),
            (WritableByteChannel) Channels.newChannel(wire),
            new ConnectionInfo(0, null, null, null),
            _ -> {
                handled.incrementAndGet();
                return Response.ok("handled");
            },
            ServerConfig.DEFAULT, // writeTimeout 30 s: past the timeout of these tests
            ByteBuffer.allocate(0));

    private static Http2Stream openStream(int streamId, int sendWindow) {
        var stream = new Http2Stream(streamId, 65_535, sendWindow);
        stream.open();
        return stream;
    }

    /** The {type, stream id} of every frame written so far. */
    private List<int[]> frames() {
        var frames = new ArrayList<int[]>();
        ByteBuffer bytes;
        synchronized (wire) {
            bytes = ByteBuffer.wrap(wire.toByteArray());
        }
        while (bytes.remaining() >= 9) {
            int length = ((bytes.get() & 0xFF) << 16) | ((bytes.get() & 0xFF) << 8) | (bytes.get() & 0xFF);
            int type = bytes.get() & 0xFF;
            bytes.get(); // flags
            int streamId = bytes.getInt() & 0x7FFF_FFFF;
            bytes.position(bytes.position() + length);
            frames.add(new int[] {type, streamId});
        }
        return frames;
    }

    private long framesOf(int type, int streamId) {
        return frames().stream().filter(f -> f[0] == type && f[1] == streamId).count();
    }

    /**
     * A stream reset (here by the peer, which cancels it) before its handler thread runs: the handler
     * is skipped. Before the fix it ran in full, its response then dropped.
     */
    @Test
    void aStreamCancelledBeforeItsThreadRunsSkipsTheHandler() {
        var stream = openStream(1, 65_535);
        stream.request().initStreamId(1);
        stream.cancel();

        connection.dispatchStream(stream, false);

        assertEquals(0, handled.get(), "handler invocations");
        assertEquals(List.of(), frames().stream().map(f -> f[0]).toList(), "frames written");
    }

    /**
     * Once this endpoint sent RST_STREAM on a stream, nothing else goes out on it (RFC 9113 §5.1): not
     * the gRPC transports' header and trailer blocks, which ignored the reset, nor a DATA frame. The
     * header blocks are refused before they are encoded, so the HPACK context stays in step.
     */
    @Test
    void aStreamThisEndpointResetGetsNoHeadersNorData() throws IOException {
        var stream = openStream(3, 65_535);
        connection.resetStream(stream, Http2ErrorCode.CANCEL);

        var headers = Headers.builder().add("content-type", "application/grpc").build();
        assertThrows(IOException.class, () -> connection.writeResponseHeaders(stream, 200, headers, false));
        assertThrows(IOException.class, () -> connection.writeTrailers(stream, headers));
        assertThrows(IOException.class, () -> connection.sendDataChunked(stream, new byte[5], 0, 5, false));
        assertThrows(IOException.class, () -> connection.sendDataChunked(stream, new byte[0], 0, 0, true));

        assertEquals(1, framesOf(TYPE_RST_STREAM, 3), "RST_STREAM frames");
        assertEquals(0, framesOf(TYPE_HEADERS, 3), "HEADERS frames after the reset");
        assertEquals(0, framesOf(TYPE_DATA, 3), "DATA frames after the reset");
    }

    /**
     * A stream the peer reset gets nothing either, even when the reset did not cancel the stream's
     * writer first.
     */
    @Test
    void aStreamThePeerResetGetsNoHeadersNorData() {
        var stream = openStream(5, 65_535);
        stream.markResetReceived();

        var headers = Headers.builder().add("grpc-status", "0").build();
        assertThrows(IOException.class, () -> connection.writeTrailers(stream, headers));
        assertThrows(IOException.class, () -> connection.sendDataChunked(stream, new byte[0], 0, 0, true));

        assertEquals(List.of(), frames().stream().map(f -> f[0]).toList(), "frames written");
    }

    /**
     * A gRPC deadline cancels its stream while the sender is parked on the connection window: the
     * sender must wake at once, not after writeTimeout (30 s here). Before the fix the cancel woke
     * only the stream's own condition.
     */
    @Test
    void aCancelWakesASenderParkedOnTheConnectionWindow() throws Exception {
        var drainer = openStream(7, 1 << 20);
        connection.sendDataChunked(drainer, new byte[65_535], 0, 65_535, false); // the connection window is now 0

        var parked = openStream(9, 65_535);
        var failure = new AtomicReference<Throwable>();
        Thread sender = Thread.ofVirtual().start(() -> {
            try {
                connection.sendDataChunked(parked, new byte[10], 0, 10, false);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        awaitParked(sender);
        assertTrue(sender.isAlive(), "the sender should wait for the connection window");

        parked.cancel(); // what the gRPC deadline watchdog does

        assertTrue(sender.join(Duration.ofSeconds(2)), "the sender still waits after the cancel");
        assertInstanceOf(IOException.class, failure.get());
        assertEquals(0, framesOf(TYPE_DATA, 9), "DATA frames of the cancelled stream");
    }

    /** A stream cut for its deadline still sends the write that ends it when both windows hold it now. */
    @Test
    void anExpiredStreamSendsItsLastWriteWhenBothWindowsAreOpen() throws IOException {
        var stream = openStream(11, 65_535);
        stream.expire();

        connection.sendDataChunked(stream, new byte[10], 0, 10, true);

        assertEquals(1, framesOf(TYPE_DATA, 11), "DATA frames of the expired stream");
    }

    @Test
    void anExpiredStreamDoesNotWaitForTheConnectionWindowToSendItsLastWrite() throws IOException {
        var drainer = openStream(13, 1 << 20);
        connection.sendDataChunked(drainer, new byte[65_535], 0, 65_535, false); // the connection window is now 0
        var stream = openStream(15, 65_535);
        stream.expire();

        assertThrows(IOException.class, () -> connection.sendDataChunked(stream, new byte[10], 0, 10, true));

        assertEquals(0, framesOf(TYPE_DATA, 15), "DATA frames of the expired stream");
    }

    @Test
    void anExpiredStreamDoesNotWaitForItsOwnWindowToSendItsLastWrite() {
        var stream = openStream(17, 0);
        stream.expire();

        assertThrows(IOException.class, () -> connection.sendDataChunked(stream, new byte[10], 0, 10, true));

        assertEquals(0, framesOf(TYPE_DATA, 17), "DATA frames of the expired stream");
    }

    @Test
    void anExpiredStreamSendsOnlyWhatTheConnectionWindowHoldsOfItsLastWrite() throws IOException {
        var drainer = openStream(19, 1 << 20);
        connection.sendDataChunked(drainer, new byte[65_535 - 4], 0, 65_535 - 4, false); // 4 bytes of window left
        var stream = openStream(21, 65_535);
        stream.expire();

        // the connection floor of a write of 4 bytes is 4: the window holds it, the write is sent
        connection.sendDataChunked(stream, new byte[4], 0, 4, true);

        assertEquals(1, framesOf(TYPE_DATA, 21), "DATA frames of the expired stream");
    }

    /**
     * Waits up to 5 s for {@code thread} to park in a timed wait: the bounded wait for the connection
     * window ({@code writeTimeout}). A thread that ends first fails the test.
     */
    private static void awaitParked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(thread.isAlive(), "the sender ended instead of waiting for the connection window");
            assertTrue(System.nanoTime() < deadline, "the sender never parked: " + thread.getState());
            thread.join(Duration.ofMillis(5)); // returns at once if the thread ends
        }
    }
}
