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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The reads of an HTTP/1.1 request body wait {@code readTimeout} in all while they bring less than the progress that
 * starts a new wait (BUG-20270101-101): a body sent a byte at a time, each byte just within the timeout, is cut; one
 * that keeps moving is not.
 */
class TimedReadChannelProgressTest {

    private static final Duration TIMEOUT = Duration.ofMillis(300);
    private static final long GAP_NANOS = Duration.ofMillis(50).toNanos();

    private final ConnectionWatchdog watchdog = new ConnectionWatchdog(() -> {});

    @AfterEach
    void stopWatchdog() {
        watchdog.stop();
    }

    @Test
    void aBodyThatTricklesAByteWithinEachReadTimeoutIsCutOnceTheTimeoutIsSpent() {
        var channel = TimedReadChannel.makingProgress(new Trickle(1), watchdog, TIMEOUT, "Request body", 1_024)
                .restart();
        long start = System.nanoTime();
        var failure = assertThrows(SocketTimeoutException.class, () -> {
            for (int i = 0; i < 1_000; i++) channel.read(ByteBuffer.allocate(1));
        });
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(elapsedMs >= 250 && elapsedMs < 2_000, "cut at the timeout of the whole body: " + elapsedMs + " ms");
        assertTrue(failure.getMessage().startsWith("Request body read timed out"), failure.getMessage());
    }

    @Test
    void aBodyThatKeepsMovingIsNotCut() throws IOException {
        // 5 bytes per 50 ms and a progress of 20 bytes: a new wait every 200 ms, so well under the 300 ms
        var channel = TimedReadChannel.makingProgress(new Trickle(5), watchdog, TIMEOUT, "Request body", 20)
                .restart();
        long start = System.nanoTime();
        int bytes = 0;
        while (bytes < 200) bytes += channel.read(ByteBuffer.allocate(5));

        assertTrue((System.nanoTime() - start) / 1_000_000 > 1_000, "ran for several timeouts");
    }

    @Test
    void aRestartGivesTheNextBodyTheWholeTimeout() throws IOException {
        var channel = TimedReadChannel.makingProgress(new Trickle(1), watchdog, TIMEOUT, "Request body", 1_024);
        for (int body = 0; body < 3; body++) {
            channel.restart();
            for (int i = 0; i < 3; i++) assertEquals(1, channel.read(ByteBuffer.allocate(1)));
        }
    }

    @Test
    void aDisabledTimeoutGivesNoChannel() {
        assertNull(TimedReadChannel.makingProgress(new Trickle(1), watchdog, Duration.ZERO, "Request body", 1_024));
        assertNull(TimedReadChannel.makingProgress(new Trickle(1), watchdog, null, "Request body", 1_024));
    }

    /** Delivers {@code perRead} bytes per read, {@link #GAP_NANOS} after the read started. */
    private record Trickle(int perRead) implements ReadableByteChannel {

        @Override
        public int read(ByteBuffer dst) {
            long deadline = System.nanoTime() + GAP_NANOS;
            for (long left = GAP_NANOS; left > 0; left = deadline - System.nanoTime()) {
                LockSupport.parkNanos(left);
            }
            int n = Math.min(perRead, dst.remaining());
            for (int i = 0; i < n; i++) dst.put((byte) 'a');
            return n;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // nothing to release
        }
    }
}
