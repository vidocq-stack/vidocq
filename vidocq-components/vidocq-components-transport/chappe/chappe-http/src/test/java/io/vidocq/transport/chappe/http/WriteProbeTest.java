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
package io.vidocq.transport.chappe.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.WritableByteChannel;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A write bounded by {@code writeTimeout} is probed while it waits (BUG-20270102-07): on Linux a write blocked on a
 * full send buffer is woken only once a third of that buffer is free again, so a client that reads steadily but
 * slowly leaves it parked longer than the timeout although the socket would take bytes. The probe wakes it, the JDK
 * tries the write again, and it returns with what the socket took; a write the socket takes nothing of is still cut
 * at {@code writeTimeout}.
 */
class WriteProbeTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private static final Duration ROOM_AFTER = Duration.ofMillis(300);
    private static final Duration STALL_TIMEOUT = Duration.ofMillis(400);

    private final FullSendBuffer channel = new FullSendBuffer();
    private final ConnectionWatchdog watchdog = new ConnectionWatchdog(channel);

    @AfterEach
    void stopWatchdog() {
        watchdog.stop();
    }

    @Test
    void theWatchdogWakesAWriteTheSocketCanTakeBelowItsWakeUpThreshold() throws IOException {
        channel.roomAfter(ROOM_AFTER);
        long start = System.nanoTime();

        int written = watchdog.write(channel, ByteBuffer.allocate(16_384), ConnectionWatchdog.nanos(TIMEOUT));

        assertEquals(16_384, written);
        assertReturnedBetweenRoomAndTimeout(start);
        assertFalse(watchdog.writeFired());
    }

    @Test
    void theWatchdogStillCutsAWriteTheSocketTakesNothingOf() {
        long start = System.nanoTime();

        assertThrows(
                IOException.class,
                () -> watchdog.write(channel, ByteBuffer.allocate(16_384), ConnectionWatchdog.nanos(STALL_TIMEOUT)));

        assertCutAtTheTimeout(start);
        assertTrue(watchdog.writeFired());
    }

    @Test
    void aBoundedWriteIsWokenWhenTheSocketCanTakeBytes() throws IOException {
        channel.roomAfter(ROOM_AFTER);
        long start = System.nanoTime();

        int written = BoundedWrites.writeWithTimeout(channel, channel, ByteBuffer.allocate(16_384), TIMEOUT);

        assertEquals(16_384, written);
        assertReturnedBetweenRoomAndTimeout(start);
        assertTrue(channel.isOpen());
    }

    @Test
    void aBoundedWriteTheSocketTakesNothingOfIsStillCut() {
        long start = System.nanoTime();

        assertThrows(
                AsynchronousCloseException.class,
                () -> BoundedWrites.writeWithTimeout(channel, channel, ByteBuffer.allocate(16_384), STALL_TIMEOUT));

        assertCutAtTheTimeout(start);
        assertFalse(channel.isOpen());
    }

    @Test
    void theProbeComesFourTimesPerTimeoutAndAtLeastOncePerSecond() {
        assertEquals(Duration.ofMillis(250).toNanos(), ConnectionWatchdog.probeNanos(TIMEOUT.toNanos()));
        assertEquals(
                Duration.ofSeconds(1).toNanos(),
                ConnectionWatchdog.probeNanos(Duration.ofSeconds(30).toNanos()));
        assertEquals(1, ConnectionWatchdog.probeNanos(3));
    }

    private static void assertReturnedBetweenRoomAndTimeout(long start) {
        long elapsed = System.nanoTime() - start;
        assertTrue(
                elapsed >= ROOM_AFTER.toNanos(), "returned before the socket had room: " + elapsed / 1_000_000 + " ms");
        assertTrue(
                elapsed < TIMEOUT.toNanos(), "woken only by the close at the deadline: " + elapsed / 1_000_000 + " ms");
    }

    private static void assertCutAtTheTimeout(long start) {
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(
                elapsedMs >= STALL_TIMEOUT.toMillis() && elapsedMs < 3_000, "cut at the timeout: " + elapsedMs + " ms");
    }

    /**
     * A socket whose send buffer is full, as the JDK writes to it on a virtual thread: a write parks until a wake-up,
     * then looks again, and takes the whole buffer once there is room. Room appearing wakes no one, as on Linux below
     * its wake-up threshold; a close wakes the writer, which then fails.
     */
    private static final class FullSendBuffer implements WritableByteChannel {

        private volatile boolean open = true;
        private volatile boolean roomSet;
        private volatile long roomAt;
        private volatile Thread writer;

        void roomAfter(Duration delay) {
            roomAt = System.nanoTime() + delay.toNanos();
            roomSet = true;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            writer = Thread.currentThread();
            try {
                while (true) {
                    if (!open) throw new AsynchronousCloseException();
                    if (roomSet && System.nanoTime() - roomAt >= 0) {
                        int n = src.remaining();
                        src.position(src.limit());
                        return n;
                    }
                    LockSupport.park(this);
                }
            } finally {
                writer = null;
            }
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
            Thread t = writer;
            if (t != null) LockSupport.unpark(t);
        }
    }
}
