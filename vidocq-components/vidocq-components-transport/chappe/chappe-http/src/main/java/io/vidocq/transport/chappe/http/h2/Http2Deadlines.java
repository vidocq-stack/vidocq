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

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * The deadlines that bound an HTTP/2 connection's frame loop, kept by one virtual thread per
 * connection (BUG-20261203-23). Past one of them the connection is ended by {@code onExpiry}, which
 * closes the transport and so wakes the frame loop blocked in its read.
 *
 * <ul>
 *   <li><b>Idle</b>: while the connection serves no stream, it ends {@code idleTimeout} after it
 *       started, or after its last stream ended. Only a stream being served stops it: PING,
 *       SETTINGS or any other frame that serves nothing leaves it running, so a peer cannot hold a
 *       connection with control frames alone. It is armed by whichever thread ends the last stream,
 *       while the frame loop may be blocked in a read: the reason this is not the read side of
 *       {@code ConnectionWatchdog}, which only the reading thread arms around one read.</li>
 *   <li><b>Frame</b>: a frame, or a header block (HEADERS then CONTINUATION frames), once begun
 *       must arrive within {@code readTimeout}, whether streams are served or not. Only the time the
 *       frame loop waits for the peer counts: the clock stops once a frame is read, while the server
 *       handles it (an ACK may wait for a frame writer that a slow response holds), and resumes
 *       with what is left when the loop waits again for the rest of a header block. Driven by the
 *       frame loop's thread alone.</li>
 * </ul>
 *
 * <p>A stream being served, whose handler runs, is not bounded here: a gRPC streaming call or an
 * SSE response may pause for as long as the application wants, and each of the server's own waits
 * on it is bounded elsewhere (a body read by {@code readTimeout}, a send window by
 * {@code writeTimeout}).
 */
final class Http2Deadlines {

    /** Which deadline passed: the connection's fault or the peer's. */
    enum Expiry {
        /** No stream served for {@code idleTimeout}. */
        IDLE,
        /** A frame or a header block begun and not whole within {@code readTimeout}: the peer stalled. */
        FRAME
    }

    private final long idleNanos;
    private final long frameNanos;
    private final Consumer<Expiry> onExpiry;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();

    // Guarded by lock.
    private int servedStreams;
    private int lastServedStream;
    private boolean idleArmed;
    private long idleDeadline;
    private long frameDeadline;
    private boolean expired;
    private boolean draining;
    private boolean endWhenIdle;
    private boolean stopped;
    private boolean sleeping;
    private long sleepingUntil;
    private Thread thread;

    // Written under lock by the frame loop's thread alone, so that thread may read it without it.
    private boolean frameArmed;

    // The frame loop's thread alone: when the frame clock last started, and what the frame, or the
    // header block, has spent waiting before that.
    private long frameClockStart;
    private long frameSpent;

    /**
     * @param idleNanos  the idle bound, {@code 0} for none
     * @param frameNanos the bound of a frame or a header block once begun, {@code 0} for none
     * @param onExpiry   ends the connection, told which deadline passed; run once, on the deadline
     *     thread, outside any lock
     */
    Http2Deadlines(long idleNanos, long frameNanos, Consumer<Expiry> onExpiry) {
        this.idleNanos = idleNanos;
        this.frameNanos = frameNanos;
        this.onExpiry = onExpiry;
    }

    /** The connection starts serving no stream: the idle bound runs from now. */
    void start() {
        lock.lock();
        try {
            if (servedStreams == 0) armIdle();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Stream {@code streamId} starts being served: the idle bound stops until the last one ends.
     *
     * @return {@code false} when a deadline already passed: the connection is ending, and the stream
     *     must not be served
     */
    boolean streamServed(int streamId) {
        lock.lock();
        try {
            if (expired || draining) return false;
            servedStreams++;
            lastServedStream = Math.max(lastServedStream, streamId);
            // The deadline thread, sleeping towards the idle deadline, finds nothing due when it wakes.
            idleArmed = false;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The highest stream id served: once a deadline passed, no stream is served any more, so it is
     * the last stream id a GOAWAY may name (RFC 9113 §6.8).
     */
    int lastServedStream() {
        lock.lock();
        try {
            return lastServedStream;
        } finally {
            lock.unlock();
        }
    }

    /** A stream served ended; once none is left, the idle bound runs from now, due at once after endWhenIdle(). */
    void streamEnded() {
        lock.lock();
        try {
            servedStreams--;
            if (servedStreams == 0) {
                if (endWhenIdle) armNow();
                else armIdle();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * The server stops (BUG-20261211-65): no stream is served from now on. Any thread.
     *
     * @return the highest stream id served, the last stream id the server's GOAWAY may name (RFC 9113 §6.8)
     */
    int drain() {
        lock.lock();
        try {
            draining = true;
            return lastServedStream;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Once no stream is served, now or when the last one ends, the connection ends as at its idle deadline, at once,
     * whatever {@code idleTimeout}: called once the GOAWAY of the stop is out, so it never ends the connection before
     * it. Any thread.
     */
    void endWhenIdle() {
        lock.lock();
        try {
            endWhenIdle = true;
            if (servedStreams == 0) armNow();
        } finally {
            lock.unlock();
        }
    }

    /**
     * The frame loop waits for the rest of a frame, or of a header block, it has begun: the frame
     * clock runs, with what is left of the budget. Frame loop thread only; free when already running.
     */
    void frameBegun() {
        if (frameArmed || frameNanos <= 0) return;
        lock.lock();
        try {
            frameArmed = true;
            frameClockStart = System.nanoTime();
            frameDeadline = frameClockStart + frameNanos - frameSpent;
            wake(frameDeadline);
        } finally {
            lock.unlock();
        }
    }

    /**
     * A frame was read: the clock stops while the server handles it, keeping what was spent for the
     * rest of a header block. Frame loop thread only; free when the clock was not running.
     */
    void frameRead() {
        if (!frameArmed) return;
        lock.lock();
        try {
            frameArmed = false;
            frameSpent += System.nanoTime() - frameClockStart;
        } finally {
            lock.unlock();
        }
    }

    /** The frame, or the header block, is whole: the next one gets a whole budget. Frame loop thread only. */
    void frameEnded() {
        frameRead();
        frameSpent = 0;
    }

    /** Ends the deadline thread, if any: the connection is closing. */
    void stop() {
        lock.lock();
        try {
            stopped = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** The idle deadline is due now. Under lock. */
    private void armNow() {
        idleArmed = true;
        idleDeadline = System.nanoTime();
        wake(idleDeadline);
    }

    private void armIdle() {
        if (idleNanos <= 0) return;
        idleArmed = true;
        idleDeadline = System.nanoTime() + idleNanos;
        wake(idleDeadline);
    }

    /**
     * Starts the deadline thread at the first deadline, or wakes it when it waits with nothing armed
     * or sleeps towards a later deadline than {@code deadline}. Under lock.
     */
    private void wake(long deadline) {
        if (thread == null) {
            if (stopped) return;
            thread = Thread.ofVirtual().name("chappe-h2-deadlines").start(this::watch);
        } else if (!sleeping || deadline - sleepingUntil < 0) {
            changed.signalAll();
        }
    }

    /**
     * The deadline thread: waits while nothing is armed, sleeps towards the nearest deadline, and
     * ends the connection once one passed. A deadline disarmed or moved meanwhile, or a signal,
     * takes it round the loop again.
     */
    private void watch() {
        Expiry expiry = null;
        lock.lock();
        try {
            while (!stopped && expiry == null) {
                if (!idleArmed && !frameArmed) {
                    changed.await();
                } else {
                    long until = nearest();
                    long left = until - System.nanoTime();
                    if (left > 0) {
                        sleeping = true;
                        sleepingUntil = until;
                        left = changed.awaitNanos(left);
                        sleeping = false;
                    }
                    if (left <= 0) expiry = due(System.nanoTime());
                }
            }
            if (expiry != null) expired = true;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt(); // nothing interrupts it; ends the thread if something does
        } finally {
            lock.unlock();
        }
        if (expiry != null) onExpiry.accept(expiry);
    }

    /** The deadline that passed at {@code now}, the peer's first, or {@code null} when none did. Under lock. */
    private Expiry due(long now) {
        if (frameArmed && frameDeadline - now <= 0) return Expiry.FRAME;
        if (idleArmed && idleDeadline - now <= 0) return Expiry.IDLE;
        return null;
    }

    /** The earlier of the armed deadlines, one of which at least is armed. Under lock. */
    private long nearest() {
        if (!idleArmed) return frameDeadline;
        if (!frameArmed) return idleDeadline;
        return frameDeadline - idleDeadline < 0 ? frameDeadline : idleDeadline;
    }
}
