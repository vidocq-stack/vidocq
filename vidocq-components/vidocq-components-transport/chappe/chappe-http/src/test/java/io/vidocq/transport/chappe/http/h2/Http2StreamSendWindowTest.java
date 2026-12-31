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

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The stream send window's credits, from a WINDOW_UPDATE or a change of the peer's
 * SETTINGS_INITIAL_WINDOW_SIZE, are checked and applied at once: a sender giving back a reservation
 * adds to the window concurrently, and a check followed by a separate add could wrap it past 2^31-1
 * into a negative window instead of a FLOW_CONTROL_ERROR (BUG-20261204-06).
 */
@Timeout(30)
class Http2StreamSendWindowTest {

    private static Http2Stream stream(int sendWindow) {
        return new Http2Stream(1, 65_535, sendWindow);
    }

    @Test
    void aCreditPastTheLimitIsRefusedAndLeavesTheWindowAsItWas() {
        var stream = stream(Integer.MAX_VALUE - 10);

        assertFalse(stream.creditSendWindow(11), "a credit past 2^31-1");
        assertEquals(Integer.MAX_VALUE - 10, stream.sendWindow());

        assertTrue(stream.creditSendWindow(10), "a credit up to 2^31-1");
        assertEquals(Integer.MAX_VALUE, stream.sendWindow());
    }

    @Test
    void aSettingsChangeMayMakeTheWindowNegativeButNotWrapIt() {
        var stream = stream(10);

        assertTrue(stream.creditSendWindow(-20), "a lower initial window makes it negative (§6.9.2)");
        assertEquals(-10, stream.sendWindow());

        assertFalse(stream.creditSendWindow((long) Integer.MIN_VALUE), "a change below -2^31");
        assertEquals(-10, stream.sendWindow());
        assertFalse(stream.creditSendWindow((long) Integer.MAX_VALUE + 11), "a change past 2^31-1");
        assertEquals(-10, stream.sendWindow());
    }

    /**
     * Senders reserving and giving back their reservations while the peer credits the window up to
     * its limit: every credit that would take it past 2^31-1 is refused, and the window never wraps.
     */
    @Test
    void creditsRacingReservationsGivenBackNeverWrapTheWindow() throws InterruptedException {
        var stream = stream(Integer.MAX_VALUE - 1_000_000);
        var done = new AtomicBoolean();
        var negativeSeen = new AtomicInteger();
        var senders = new ArrayList<Thread>();
        for (int i = 0; i < 8; i++) {
            senders.add(Thread.ofVirtual().start(() -> {
                while (!done.get()) {
                    int taken = stream.reserveSendWindow(1, 16_384);
                    if (stream.sendWindow() < 0) negativeSeen.incrementAndGet();
                    stream.returnSendWindow(taken);
                }
            }));
        }

        int refused = 0;
        for (int i = 0; i < 200_000 && refused < 1_000; i++) {
            if (!stream.creditSendWindow(1_000)) refused++;
            if (stream.sendWindow() < 0) negativeSeen.incrementAndGet();
        }
        done.set(true);
        for (Thread sender : senders) assertTrue(sender.join(Duration.ofSeconds(10)), "a sender never ended");

        assertTrue(refused > 0, "the credits never reached the limit");
        assertEquals(0, negativeSeen.get(), "times the window was seen negative");
        assertTrue(stream.sendWindow() > 0, "the window wrapped: " + stream.sendWindow());
    }
}
