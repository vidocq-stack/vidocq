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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * What a stream may still wait for its stream send window, from the waits and sends it records, with no clock: a write
 * that went through without waiting starts a new wait of the budget, but the waits it forgives add up, and past the
 * budget they shorten every later wait, until the stream sent {@link Http2Stream#MIN_PROGRESS_BYTES}
 * (BUG-20261216-20).
 */
class Http2StreamSendStallTest {

    private static final long BUDGET = 400;

    private static Http2Stream stream() {
        return new Http2Stream(1, 65_535, 0);
    }

    /** One write that waits {@code waited} for the window, then one that goes through without waiting. */
    private static void waitThenGoThrough(Http2Stream stream, long waited) {
        stream.sendWaited(waited);
        stream.sent(5, true);
        stream.sent(5, true);
    }

    @Test
    void aStreamThatNeverWaitedHasTheWholeBudget() {
        assertEquals(BUDGET, stream().sendStallLeft(BUDGET));
    }

    @Test
    void waitsWithoutAWriteThatGoesThroughAddUp() {
        var stream = stream();
        stream.sendWaited(150);
        stream.sent(5, true);
        stream.sendWaited(150);
        stream.sent(5, true);

        assertEquals(BUDGET - 300, stream.sendStallLeft(BUDGET));
    }

    @Test
    void aWriteThatGoesThroughForgivesTheWaitsWhileTheyStayWithinTheBudget() {
        var stream = stream();
        waitThenGoThrough(stream, 300);

        assertEquals(BUDGET, stream.sendStallLeft(BUDGET), "300 forgiven of a budget of 400");
    }

    @Test
    void forgivenWaitsPastTheBudgetShortenTheNextWaits() {
        var stream = stream();
        waitThenGoThrough(stream, 300);
        waitThenGoThrough(stream, 300);

        assertEquals(BUDGET - 200, stream.sendStallLeft(BUDGET), "600 forgiven, 200 past the budget");
    }

    @Test
    void aWindowOpenedJustEnoughForEveryOtherWriteRunsOut() {
        var stream = stream();
        int cycles = 0;
        while (stream.sendStallLeft(BUDGET) > 300 && cycles < 100) {
            waitThenGoThrough(stream, 300);
            cycles++;
        }

        assertTrue(cycles < 5, "cycles before the next wait of 300 is cut: " + cycles);
    }

    @Test
    void sendingTheProgressBytesStartsAfresh() {
        var stream = stream();
        waitThenGoThrough(stream, 390);
        waitThenGoThrough(stream, 390);
        stream.sendWaited(100);
        stream.sent(Http2Stream.MIN_PROGRESS_BYTES, true);

        assertEquals(BUDGET, stream.sendStallLeft(BUDGET));
    }

    @Test
    void theStreamHasNothingLeftOnceItWaitedTheBudgetTwiceSinceItsLastProgress() {
        var stream = stream();
        waitThenGoThrough(stream, BUDGET);
        waitThenGoThrough(stream, BUDGET);

        assertTrue(stream.sendStallLeft(BUDGET) <= 0, "left: " + stream.sendStallLeft(BUDGET));
    }
}
