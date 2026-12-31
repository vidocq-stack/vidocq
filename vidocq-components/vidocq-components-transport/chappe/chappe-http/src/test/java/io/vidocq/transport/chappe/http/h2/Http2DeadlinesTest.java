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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The deadlines of an HTTP/2 connection (BUG-20261203-23): the idle bound runs while no stream is
 * served, whichever thread ends the last one; the frame bound runs while a frame is begun, streams
 * served or not; past either, the connection is ended once and no stream is served any more.
 */
class Http2DeadlinesTest {

    private static final long SHORT = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long LONG = TimeUnit.SECONDS.toNanos(30);

    private final CountDownLatch expired = new CountDownLatch(1);
    private volatile Http2Deadlines.Expiry expiry;
    private Http2Deadlines deadlines;

    @AfterEach
    void stop() {
        if (deadlines != null) deadlines.stop();
    }

    private Http2Deadlines deadlines(long idleNanos, long frameNanos) {
        deadlines = new Http2Deadlines(idleNanos, frameNanos, kind -> {
            expiry = kind;
            expired.countDown();
        });
        return deadlines;
    }

    @Test
    void aConnectionServingNoStreamExpires() throws InterruptedException {
        deadlines(SHORT, LONG).start();

        assertTrue(expired.await(5, TimeUnit.SECONDS), "the idle deadline fires");
        assertEquals(Http2Deadlines.Expiry.IDLE, expiry);
        assertFalse(deadlines.streamServed(1), "no stream is served once the connection is ending");
    }

    @Test
    void aStreamServedHoldsTheConnection() throws InterruptedException {
        deadlines(SHORT, LONG).start();
        assertTrue(deadlines.streamServed(1));

        assertFalse(expired.await(SHORT * 4, TimeUnit.NANOSECONDS), "no idle bound while a stream is served");
    }

    @Test
    void theThreadEndingTheLastStreamArmsTheIdleBound() throws InterruptedException {
        deadlines(SHORT, LONG).start();
        assertTrue(deadlines.streamServed(1));
        assertTrue(deadlines.streamServed(3));
        Thread.ofVirtual().start(deadlines::streamEnded).join();
        assertFalse(expired.await(SHORT * 4, TimeUnit.NANOSECONDS), "one stream is still served");

        Thread.ofVirtual().start(deadlines::streamEnded).join();

        assertTrue(expired.await(5, TimeUnit.SECONDS), "the idle deadline fires once the last stream ended");
        assertEquals(Http2Deadlines.Expiry.IDLE, expiry);
        assertEquals(3, deadlines.lastServedStream(), "the GOAWAY names the last stream served");
    }

    @Test
    void aFrameBegunIsBoundedWhileStreamsAreServed() throws InterruptedException {
        deadlines(LONG, SHORT).start();
        assertTrue(deadlines.streamServed(1));

        deadlines.frameBegun();

        assertTrue(expired.await(5, TimeUnit.SECONDS), "the frame deadline fires");
        assertEquals(Http2Deadlines.Expiry.FRAME, expiry);
    }

    @Test
    void aFrameEndedInTimeDisarmsItsBound() throws InterruptedException {
        deadlines(LONG, SHORT).start();
        deadlines.frameBegun();
        deadlines.frameRead();
        deadlines.frameEnded();

        assertFalse(expired.await(SHORT * 4, TimeUnit.NANOSECONDS), "nothing fires once the frame ended");
    }

    /** The time the server spends handling a frame read (its ACK waiting for the writer) is not the peer's. */
    @Test
    void aFrameReadIsNotTimedWhileTheServerHandlesIt() throws InterruptedException {
        deadlines(LONG, SHORT).start();
        deadlines.frameBegun();
        deadlines.frameRead();

        assertFalse(expired.await(SHORT * 4, TimeUnit.NANOSECONDS), "the clock stops once the frame is read");

        deadlines.frameBegun(); // the header block goes on: its clock resumes
        assertTrue(expired.await(5, TimeUnit.SECONDS), "and runs out");
        assertEquals(Http2Deadlines.Expiry.FRAME, expiry);
    }

    /** A header block keeps the time it already spent waiting for its frames: the bound is the block's. */
    @Test
    void aHeaderBlockKeepsTheTimeItSpentWaiting() throws InterruptedException {
        long budget = TimeUnit.SECONDS.toNanos(1);
        deadlines(LONG, budget).start();
        deadlines.frameBegun();
        assertFalse(expired.await(800, TimeUnit.MILLISECONDS), "800 ms of the 1 s budget spent");
        deadlines.frameRead();

        deadlines.frameBegun();

        assertTrue(expired.await(700, TimeUnit.MILLISECONDS), "the block's last 200 ms, not a new second");
    }

    /** A frame that ended gives the next one a whole budget. */
    @Test
    void aFrameEndedGivesTheNextOneAWholeBudget() throws InterruptedException {
        long budget = TimeUnit.SECONDS.toNanos(1);
        deadlines(LONG, budget).start();
        deadlines.frameBegun();
        assertFalse(expired.await(800, TimeUnit.MILLISECONDS), "800 ms of the 1 s budget spent");
        deadlines.frameRead();
        deadlines.frameEnded();

        deadlines.frameBegun();

        assertFalse(expired.await(700, TimeUnit.MILLISECONDS), "a new frame, a new second");
    }

    @Test
    void zeroBoundsArmNothing() throws InterruptedException {
        deadlines(0, 0).start();
        deadlines.frameBegun();

        assertFalse(expired.await(SHORT * 2, TimeUnit.NANOSECONDS), "no bound: nothing fires");
        assertTrue(deadlines.streamServed(1));
    }

    @Test
    void aStoppedConnectionNeverExpires() throws InterruptedException {
        deadlines(SHORT, LONG).start();
        deadlines.stop();

        assertFalse(expired.await(SHORT * 4, TimeUnit.NANOSECONDS), "a stopped deadline thread fires nothing");
    }
}
