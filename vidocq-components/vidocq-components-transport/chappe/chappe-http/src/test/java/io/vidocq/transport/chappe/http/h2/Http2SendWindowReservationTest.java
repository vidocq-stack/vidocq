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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.ConnectionInfo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The connection send window is shared by every stream of the connection: a sender reserves what it
 * sends before it writes, and gives back what it could not write (BUG-20261204-06). Played on a
 * connection whose wire is a byte array, with a gate that holds a write mid-flush.
 */
@Timeout(30)
class Http2SendWindowReservationTest {

    private static final int TYPE_DATA = 0x0;
    private static final int CONNECTION_WINDOW = 65_535;

    private final ByteArrayOutputStream wire = new ByteArrayOutputStream();
    private final CountDownLatch writeHeld = new CountDownLatch(1);
    private final CountDownLatch releaseWrite = new CountDownLatch(1);
    private volatile boolean gated;

    /** Copies what the connection writes to {@link #wire}; while {@link #gated}, holds the first write. */
    private final WritableByteChannel gate = new WritableByteChannel() {
        private final WritableByteChannel sink = Channels.newChannel(wire);

        @Override
        public int write(ByteBuffer src) throws IOException {
            if (gated) {
                writeHeld.countDown();
                try {
                    if (!releaseWrite.await(20, TimeUnit.SECONDS)) throw new IOException("write never released");
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
            synchronized (wire) {
                return sink.write(src);
            }
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // the wire is a byte array
        }
    };

    private final Http2Connection connection = new Http2Connection(
            Channels.newChannel(new ByteArrayInputStream(new byte[0])),
            gate,
            new ConnectionInfo(0, null, null, null),
            _ -> Response.ok("unused"),
            ServerConfig.DEFAULT, // writeTimeout 30 s: past the timeout of these tests
            ByteBuffer.allocate(0));

    private static Http2Stream openStream(int streamId, int sendWindow) {
        var stream = new Http2Stream(streamId, 65_535, sendWindow);
        stream.open();
        return stream;
    }

    /** The DATA payload bytes written so far, all streams together. */
    private long dataBytes() {
        long total = 0;
        for (int[] frame : frames()) {
            if (frame[0] == TYPE_DATA) total += frame[2];
        }
        return total;
    }

    /** The DATA payload bytes written so far on {@code streamId}. */
    private long dataBytes(int streamId) {
        long total = 0;
        for (int[] frame : frames()) {
            if (frame[0] == TYPE_DATA && frame[1] == streamId) total += frame[2];
        }
        return total;
    }

    /** The {type, stream id, length} of every frame written so far. */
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
            frames.add(new int[] {type, streamId, length});
        }
        return frames;
    }

    private Thread send(Http2Stream stream, int length, AtomicReference<Throwable> failure) {
        return Thread.ofVirtual().start(() -> {
            try {
                connection.sendDataChunked(stream, new byte[length], 0, length, false);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
    }

    /**
     * A stream that reads the connection window while another stream's write of what is left of it
     * is under way must not send too: before the fix, the first stream charged the window only once
     * its write returned, so the second saw the same 1,000 bytes and sent them as well, 1,000 bytes
     * past the window, which a client enforcing it answers with GOAWAY(FLOW_CONTROL_ERROR).
     */
    @Test
    void aStreamDoesNotSpendTheConnectionWindowAnotherStreamIsWriting() throws Exception {
        var drainer = openStream(1, 1 << 20);
        connection.sendDataChunked(drainer, new byte[CONNECTION_WINDOW - 1_000], 0, CONNECTION_WINDOW - 1_000, false);

        var first = openStream(3, 1 << 20);
        var second = openStream(5, 1 << 20);
        var firstFailure = new AtomicReference<Throwable>();
        var secondFailure = new AtomicReference<Throwable>();

        gated = true;
        Thread writer = send(first, 1_000, firstFailure);
        assertTrue(writeHeld.await(5, TimeUnit.SECONDS), "the first stream's write never began");

        Thread late = send(second, 1_000, secondFailure);
        awaitBlocked(late); // on the write lock before the fix, on the connection window after it

        gated = false;
        releaseWrite.countDown();
        assertTrue(writer.join(Duration.ofSeconds(5)), "the first stream's write never ended");
        assertNull(firstFailure.get(), "the first stream's write failed");
        awaitParkedOrEnded(late);

        assertEquals(1_000, dataBytes(3), "DATA bytes of the first stream");
        assertEquals(0, dataBytes() - CONNECTION_WINDOW, "DATA bytes past the connection window (second stream: 5)");
        assertTrue(late.isAlive(), "the second stream should wait for the connection window");

        second.cancel();
        assertTrue(late.join(Duration.ofSeconds(5)), "the second stream still waits after its cancel");
        assertInstanceOf(IOException.class, secondFailure.get());
    }

    /**
     * A hundred streams sending at once spend the connection window, never more, and the senders
     * that found it closed wait for it. Each writes 771 bytes, which divide the window: a write waits for
     * the connection window to hold what it writes, up to 1 KiB, so no frame is smaller.
     */
    @Test
    void concurrentStreamsSpendTheConnectionWindowExactly() throws Exception {
        int senders = 100;
        var streams = new ArrayList<Http2Stream>();
        var threads = new ArrayList<Thread>();
        var failure = new AtomicReference<Throwable>();
        for (int i = 0; i < senders; i++) {
            var stream = openStream(2 * i + 1, 1 << 20);
            streams.add(stream);
            threads.add(send(stream, 771, failure));
        }
        for (Thread thread : threads) awaitParkedOrEnded(thread);

        assertEquals(CONNECTION_WINDOW, dataBytes(), "DATA bytes once the connection window is spent");

        streams.forEach(Http2Stream::cancel);
        for (Thread thread : threads) assertTrue(thread.join(Duration.ofSeconds(5)), "a sender still waits");
    }

    /**
     * A stream reset by the peer while it reserved the window writes nothing: what it reserved goes
     * back to the connection, and another stream can send all of it at once.
     */
    @Test
    void aWriteRefusedOnAResetStreamGivesTheWindowBack() throws Exception {
        var reset = openStream(1, 1 << 20);
        reset.markResetReceived(); // reset, not cancelled: the write itself is refused
        assertThrows(IOException.class, () -> connection.sendDataChunked(reset, new byte[1_000], 0, 1_000, false));

        var next = openStream(3, 1 << 20);
        var failure = new AtomicReference<Throwable>();
        Thread sender = send(next, CONNECTION_WINDOW, failure);
        assertTrue(sender.join(Duration.ofSeconds(5)), "the window the reset stream reserved was not given back");
        assertNull(failure.get());
        assertEquals(CONNECTION_WINDOW, dataBytes(3), "DATA bytes of the next stream");
    }

    /**
     * A stream that reserved more of its own window than the connection window had left gives the
     * rest back to its stream window: the stream window then holds what it held less what was sent. The
     * connection window holds 1 KiB, the floor of the frame the stream sends.
     */
    @Test
    void whatTheConnectionWindowCouldNotTakeGoesBackToTheStreamWindow() throws Exception {
        var drainer = openStream(1, 1 << 20);
        connection.sendDataChunked(drainer, new byte[CONNECTION_WINDOW - 1_024], 0, CONNECTION_WINDOW - 1_024, false);

        var stream = openStream(3, 100_000);
        var failure = new AtomicReference<Throwable>();
        Thread sender = send(stream, 5_000, failure);
        awaitParkedOrEnded(sender);

        assertTrue(sender.isAlive(), "the stream should wait for the connection window");
        assertEquals(1_024, dataBytes(3), "DATA bytes of the stream");
        assertEquals(98_976, stream.sendWindow(), "the stream window");

        stream.cancel();
        assertTrue(sender.join(Duration.ofSeconds(5)), "the stream still waits after its cancel");
    }

    /**
     * A credit the peer sends while a sender is parked on a floor of 1 KiB serves a request when it opens the window to
     * 8 KiB, even when a sender that was not parked takes all of it before the connection decides: the decision is made on
     * the window the credit produced. Before, it read the window again, found 0, and counted the credit as one that
     * serves no request: a connection whose window is its bottleneck would end with GOAWAY(ENHANCE_YOUR_CALM) once
     * more than 100 a second of them were counted.
     */
    @Test
    void aCreditAnotherSenderTakesBeforeTheDecisionStillServedARequest() throws Exception {
        var drainer = openStream(1, 1 << 20);
        connection.sendDataChunked(drainer, new byte[CONNECTION_WINDOW], 0, CONNECTION_WINDOW, false);
        var parked = openStream(3, 1 << 20);
        var failure = new AtomicReference<Throwable>();
        Thread waiting = send(parked, 1_024, failure);
        awaitParkedOrEnded(waiting);
        assertTrue(waiting.isAlive(), "the sender should wait for the connection window");

        var taker = openStream(5, 1 << 20);
        boolean served = connection.creditConnectionSendWindow(8_192, () -> {
            try {
                connection.sendDataChunked(taker, new byte[8_192], 0, 8_192, false); // the window, taken
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        assertEquals(8_192, dataBytes(5), "the other sender took the 8 KiB the credit opened");
        assertTrue(served, "a credit that opened the window to 8 KiB served the sender that waits for 1 KiB");

        parked.cancel();
        assertTrue(waiting.join(Duration.ofSeconds(5)), "the parked sender still waits after its cancel");
    }

    /** Waits up to 5 s for {@code thread} to block, on a lock or a condition. */
    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(thread.isAlive(), "the sender ended instead of blocking");
            assertTrue(System.nanoTime() < deadline, "the sender never blocked: " + thread.getState());
            thread.join(Duration.ofMillis(5)); // returns at once if the thread ends
        }
    }

    /**
     * Waits up to 5 s for {@code thread} to end or to park in a timed wait, the bounded wait for a
     * send window ({@code writeTimeout}).
     */
    private static void awaitParkedOrEnded(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && thread.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(System.nanoTime() < deadline, "the sender neither ended nor parked: " + thread.getState());
            thread.join(Duration.ofMillis(5)); // returns at once if the thread ends
        }
    }
}
