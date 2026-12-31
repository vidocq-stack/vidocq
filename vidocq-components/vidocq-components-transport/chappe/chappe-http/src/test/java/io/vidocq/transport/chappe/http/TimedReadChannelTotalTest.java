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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A {@linkplain TimedReadChannel#total total} channel bounds its reads together (BUG-20261203-24): every
 * read completes well under the timeout, and the reads are still cut once their sum reaches it.
 */
class TimedReadChannelTotalTest {

    private static final Duration TIMEOUT = Duration.ofMillis(300);

    /** Each read parks for this long, then delivers one byte: well under {@link #TIMEOUT}. */
    private static final long BYTE_GAP_NANOS = Duration.ofMillis(50).toNanos();

    private final AtomicBoolean closed = new AtomicBoolean();
    private final ConnectionWatchdog watchdog = new ConnectionWatchdog(() -> closed.set(true));

    @AfterEach
    void stopWatchdog() {
        watchdog.stop();
    }

    @Test
    void readsThatEachCompleteAreCutOnceTheirSumReachesTheTimeout() {
        TimedReadChannel channel = TimedReadChannel.total(new OneByteAtATime(), watchdog, TIMEOUT, "Request head");
        long start = System.nanoTime();
        int bytes = readUntilTimedOut(channel.restart());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(bytes >= 2, "several reads completed before the deadline: " + bytes);
        assertTrue(elapsedMs >= 250, "cut at the deadline, not earlier (" + elapsedMs + " ms)");
        assertTrue(elapsedMs < 2_000, "cut at the deadline, not much later (" + elapsedMs + " ms)");
    }

    /**
     * Four heads of three bytes, about 150 ms each: together twice the timeout, each half of it. The
     * budget starts again with each head, so none is cut.
     */
    @Test
    void aRestartGivesTheNextReadsAFreshBudget() throws IOException {
        TimedReadChannel channel = TimedReadChannel.total(new OneByteAtATime(), watchdog, TIMEOUT, "Request head");
        for (int head = 0; head < 4; head++) {
            channel.restart();
            for (int b = 0; b < 3; b++) {
                assertEquals(1, channel.read(ByteBuffer.allocate(1)), "head " + head + ", byte " + b);
            }
        }
        assertFalse(closed.get(), "the watchdog never closed the connection");
    }

    /**
     * BUG-20261204-05: a starting-within channel, the drain's, stops at its deadline between two reads. A read started
     * before the deadline gets its bytes, and the watchdog never closes the connection: it may then close gracefully.
     */
    @Test
    void aStartingWithinChannelStopsBetweenTwoReadsWithoutClosing() {
        TimedReadChannel channel =
                TimedReadChannel.startingWithin(new OneByteAtATime(), watchdog, TIMEOUT, "Request body drain");
        long start = System.nanoTime();
        int bytes = readUntilTimedOut(channel.restart());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(bytes >= 2, "several reads completed before the deadline: " + bytes);
        assertTrue(elapsedMs >= 300, "the last read started before the deadline ended after it (" + elapsedMs + " ms)");
        assertTrue(elapsedMs < 2_000, "stopped soon after the deadline (" + elapsedMs + " ms)");
        assertFalse(closed.get(), "the watchdog never closed the connection");
        assertNull(
                TimedReadChannel.startingWithin(new OneByteAtATime(), watchdog, Duration.ZERO, "Request body drain"));
    }

    @Test
    void aDisabledTimeoutGivesNoChannel() {
        assertNull(TimedReadChannel.total(new OneByteAtATime(), watchdog, Duration.ZERO, "Request head"));
        assertNull(TimedReadChannel.total(new OneByteAtATime(), watchdog, Duration.ofMillis(-1), "Request head"));
        assertNull(TimedReadChannel.total(new OneByteAtATime(), watchdog, null, "Request head"));
    }

    /** Reads one byte at a time until the channel times out; returns the bytes read before. */
    private static int readUntilTimedOut(ReadableByteChannel channel) {
        int bytes = 0;
        try {
            for (int i = 0; i < 1_000; i++) {
                bytes += channel.read(ByteBuffer.allocate(1));
            }
        } catch (SocketTimeoutException _) {
            return bytes;
        } catch (IOException e) {
            fail("expected a SocketTimeoutException", e);
        }
        return fail("the reads were never cut: " + bytes + " bytes read");
    }

    /** A channel that delivers one byte per read, {@link #BYTE_GAP_NANOS} after the read started. */
    private static final class OneByteAtATime implements ReadableByteChannel {

        @Override
        public int read(ByteBuffer dst) {
            long deadline = System.nanoTime() + BYTE_GAP_NANOS;
            for (long left = BYTE_GAP_NANOS; left > 0; left = deadline - System.nanoTime()) {
                LockSupport.parkNanos(left); // the pause is the stimulus: a slow but progressing peer
            }
            dst.put((byte) 'a');
            return 1;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // nothing to close
        }
    }
}
