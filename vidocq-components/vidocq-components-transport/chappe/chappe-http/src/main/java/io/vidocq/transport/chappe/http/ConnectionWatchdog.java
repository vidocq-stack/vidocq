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

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * The deadlines of one connection's blocking waits, kept by one virtual thread per connection.
 *
 * <p>{@code SO_TIMEOUT} is a silent no-op for blocking {@link java.nio.channels.SocketChannel}
 * reads and writes, and {@code Selector.select} would pin the carrier thread. A wait is bounded
 * by closing the connection at its deadline, which wakes the blocked read or write with an
 * {@code AsynchronousCloseException}. Until CHAPPE-022 every bounded wait started its own
 * watchdog virtual thread, slept it and interrupted it when the wait ended: the wait for a next
 * keep-alive request and every flush of a response each cost a thread start, a timed park and an
 * {@code InterruptedException} per request, which JFR counted at 40 000 requests per second as
 * 80 000 threads and exceptions per second.
 *
 * <p>Here a wait arms a deadline, a field write and a compare-and-set, on one of two slots: the
 * read side (the wait for a next request, a read of its head, a body read) and the write side (a
 * response write).
 * The connection's one watchdog thread, started at the first armed wait, sleeps to the nearest
 * deadline and parks while nothing is armed; it never starts another thread. On a connection
 * only its own thread reads, and only one thread writes at a time, so one deadline per side is
 * enough: arming a side that already holds a live deadline is a programming error. One exception
 * on the read side: a WebSocket session's close hook arms it once, from whichever thread sent the
 * Close frame (CHAPPE-056). That is safe because the session's read loop never arms it: the reads
 * inside a frame are bounded by a second watchdog of the session (BUG-20261203-20); a change that
 * arms this one there, an idle bound for one, must not collide with the hook.
 *
 * <p>A wait that completes and the watchdog that fires race on the slot: exactly one of them
 * wins, so a wait that ends at the deadline either returns on an open connection or fails on a
 * closed one, never both.
 *
 * <p>A write is probed while it waits (BUG-20270102-07). Once the send buffer is full, Linux wakes
 * a blocked write only when about a third of that buffer is free again, about 1.4 MiB on loopback:
 * a client that reads steadily, but less than that within {@code writeTimeout}, would leave the
 * write parked until its deadline although the socket takes bytes. Every {@link #probeNanos} (a
 * quarter of the timeout, at most a second) the watchdog unparks the writing thread. On a virtual
 * thread the JDK's write parks with {@code LockSupport} and tries again after any wake-up, as a
 * spurious one may come at any time: it returns with what the socket took, and the caller's next
 * write arms a new deadline. A socket that takes nothing, the peer having stopped reading, parks
 * the write again, and the deadline is unchanged: it fires at {@code writeTimeout} as before. The
 * probe only runs while a write waits, so a reader that keeps up costs nothing; on a platform
 * thread the JDK polls the socket in the kernel, the wake-up does not reach it, and the write
 * wakes as before.
 */
final class ConnectionWatchdog {

    /**
     * One armed wait: its own identity, so a stale deadline is never mistaken for a new one. A
     * class, not a record: it is compared by identity only.
     */
    static final class Deadline {
        private final long nanos;
        /** The thread whose write this bounds, probed while it waits; {@code null} for a read. */
        private final Thread writer;

        private final long probeNanos;
        /** When the write is probed next; read and written by the watchdog thread only, once armed. */
        private long nextProbe;

        private Deadline(long nanos) {
            this(nanos, null, 0, nanos);
        }

        private Deadline(long nanos, Thread writer, long probeNanos, long firstProbe) {
            this.nanos = nanos;
            this.writer = writer;
            this.probeNanos = probeNanos;
            this.nextProbe = firstProbe;
        }

        /** The earlier of the deadline and, for a write, its next probe: when the watchdog must wake for it. */
        private long wakeAt() {
            return writer != null && nextProbe - nanos < 0 ? nextProbe : nanos;
        }
    }

    /**
     * Longest bound applied: a larger timeout (up to {@code ChronoUnit.FOREVER}) is saturated to
     * it, about 73 years, so the deadline arithmetic in nanoseconds cannot overflow.
     */
    static final Duration MAX_TIMEOUT = Duration.ofNanos(Long.MAX_VALUE / 4);

    /** The watchdog fired on this side and closed the connection: terminal. */
    private static final Deadline FIRED = new Deadline(0);

    private final Closeable closeable;
    private final AtomicReference<Deadline> read = new AtomicReference<>();
    private final AtomicReference<Deadline> write = new AtomicReference<>();

    /** The watchdog thread, started at the first armed wait. */
    private final AtomicReference<Thread> thread = new AtomicReference<>();

    private volatile boolean idle;
    /** The deadline the thread sleeps towards, {@code Long.MAX_VALUE} when it does not sleep. */
    private volatile long parkedUntil = Long.MAX_VALUE;

    private volatile boolean stopped;

    /** @param closeable what is closed at a deadline: the connection */
    ConnectionWatchdog(Closeable closeable) {
        this.closeable = closeable;
    }

    /** {@code timeout} in nanoseconds, saturated to {@link #MAX_TIMEOUT}; {@code 0} when it means no bound. */
    static long nanos(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) return 0;
        return (timeout.compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : timeout).toNanos();
    }

    /** Longest period between two probes of a blocked write. */
    static final long MAX_PROBE_NANOS = Duration.ofSeconds(1).toNanos();

    /**
     * How often a write blocked for {@code timeoutNanos} (positive) is probed: a quarter of the timeout, at most
     * {@link #MAX_PROBE_NANOS}, at least a nanosecond.
     */
    static long probeNanos(long timeoutNanos) {
        return Math.clamp(timeoutNanos / 4, 1, MAX_PROBE_NANOS);
    }

    /**
     * Arms the read side for a wait that starts now, or returns {@code null} when the watchdog
     * already closed the connection from that side.
     */
    Deadline armRead(long timeoutNanos) {
        return arm(read, timeoutNanos);
    }

    /** Disarms the read side; {@code false} when the watchdog fired meanwhile: the wait ended by the close. */
    boolean disarmRead(Deadline deadline) {
        return read.compareAndSet(deadline, null);
    }

    /** Whether the watchdog closed the connection from the read side. */
    boolean readFired() {
        return read.get() == FIRED;
    }

    /** Whether the watchdog closed the connection from the write side. */
    boolean writeFired() {
        return write.get() == FIRED;
    }

    /**
     * One blocking write bounded by {@code timeoutNanos}, none when it is {@code 0} or less: at the
     * deadline the connection is closed, which wakes the write. While it waits, the write is probed
     * every {@link #probeNanos}: see the class comment.
     *
     * @return the number of bytes written
     * @throws IOException on I/O failure, including the close at the deadline, which the caller
     *         treats as a dead connection
     */
    int write(WritableByteChannel channel, ByteBuffer buffer, long timeoutNanos) throws IOException {
        if (timeoutNanos <= 0) return channel.write(buffer);
        Deadline deadline = armWrite(timeoutNanos);
        if (deadline == null) throw new ClosedChannelException();
        int n;
        boolean returned = false;
        try {
            n = channel.write(buffer);
            returned = true;
        } finally {
            // A failure of the write, an exception or an error, disarms the deadline too.
            if (!returned) write.compareAndSet(deadline, null);
        }
        if (!write.compareAndSet(deadline, null)) {
            throw writeTimedOut();
        }
        return n;
    }

    /**
     * One {@link FileChannel#transferTo} to {@code target} bounded by {@code timeoutNanos}, none when it is
     * {@code 0} or less: at the deadline the connection is closed, which ends a {@code sendfile} blocked on a
     * client that does not read. Arms the write side, as {@link #write} does.
     *
     * @return the number of bytes transferred, {@code 0} when the socket took none right away
     * @throws IOException on I/O failure, including the close at the deadline, which the caller
     *         treats as a dead connection
     */
    long transferTo(FileChannel source, long position, long count, WritableByteChannel target, long timeoutNanos)
            throws IOException {
        if (timeoutNanos <= 0) return source.transferTo(position, count, target);
        Deadline deadline = armWrite(timeoutNanos);
        if (deadline == null) throw new ClosedChannelException();
        long n;
        boolean returned = false;
        try {
            n = source.transferTo(position, count, target);
            returned = true;
        } finally {
            if (!returned) write.compareAndSet(deadline, null);
        }
        if (!write.compareAndSet(deadline, null)) {
            throw writeTimedOut();
        }
        return n;
    }

    private static IOException writeTimedOut() {
        return new IOException("Write timed out: the connection was closed by its watchdog");
    }

    /** Arms the write side for a write of the current thread that starts now, probed while it waits. */
    private Deadline armWrite(long timeoutNanos) {
        long now = System.nanoTime();
        long probe = probeNanos(timeoutNanos);
        return arm(write, new Deadline(now + timeoutNanos, Thread.currentThread(), probe, now + probe));
    }

    private Deadline arm(AtomicReference<Deadline> side, long timeoutNanos) {
        return arm(side, new Deadline(System.nanoTime() + timeoutNanos));
    }

    private Deadline arm(AtomicReference<Deadline> side, Deadline deadline) {
        // Read before the deadline is published: from then on only the watchdog thread reads its next probe.
        long wakeAt = deadline.wakeAt();
        if (!side.compareAndSet(null, deadline)) {
            if (side.get() == FIRED) return null;
            throw new IllegalStateException("A wait is already armed on this side of the connection");
        }
        wake(wakeAt);
        return deadline;
    }

    /**
     * Wakes the thread when it parks idle, or sleeps towards a deadline later than the one just
     * armed: a wait disarmed before its deadline leaves the thread sleeping towards it, and a
     * shorter wait armed meanwhile must not wait for that stale deadline. In the steady state of
     * a keep-alive connection the deadlines armed are later than the one slept towards, and no
     * wake-up is needed.
     */
    private void wake(long deadlineNanos) {
        Thread t = thread.get();
        if (t == null) {
            start();
        } else if (idle || deadlineNanos - parkedUntil < 0) {
            LockSupport.unpark(t);
        }
    }

    /** Starts the watchdog thread once; a thread losing the race to start it is never started. */
    private void start() {
        if (stopped) return;
        Thread t = Thread.ofVirtual().name("chappe-connection-watchdog").unstarted(this::watch);
        if (thread.compareAndSet(null, t)) t.start();
    }

    /** The watchdog loop: parks while nothing waits, sleeps to the nearest deadline, fires past it. */
    private void watch() {
        boolean running = true;
        while (running && !stopped) {
            running = turn();
        }
    }

    /** One turn of the watchdog loop; {@code false} once a deadline fired, which ends the watchdog. */
    private boolean turn() {
        Deadline r = read.get();
        Deadline w = write.get();
        if (r == FIRED || w == FIRED) return false;
        if (r == null && w == null) {
            parkWhileIdle();
            return true;
        }
        long now = System.nanoTime();
        probe(w, now);
        long until = nearest(r, w);
        if (until - now > 0) {
            sleepUntil(until, now);
            return true;
        }
        // A deadline passed: fire the side whose wait is still armed, and close. When the wait
        // ended between the check and the compare-and-set, the next turn looks again.
        return !fire(r, w, now);
    }

    /**
     * Probes a write whose next probe is due: wakes its thread, so that the JDK tries the write
     * again, and plans the next probe. A write the socket takes nothing of parks again, its deadline
     * unchanged.
     */
    private void probe(Deadline w, long now) {
        if (w == null || w.writer == null || w.nextProbe - now > 0) return;
        w.nextProbe = now + w.probeNanos;
        if (write.get() == w) LockSupport.unpark(w.writer);
    }

    private void parkWhileIdle() {
        // Dekker pairing with wake(): either this sees the new deadline, or the arming thread
        // sees the idle flag and unparks.
        idle = true;
        if (read.get() == null && write.get() == null && !stopped) LockSupport.park(this);
        idle = false;
    }

    /** The earlier of the armed deadlines and the next probe of a write, one wait at least being armed. */
    private static long nearest(Deadline r, Deadline w) {
        if (r == null) return w.wakeAt();
        if (w == null) return r.nanos;
        long writeWake = w.wakeAt();
        return writeWake - r.nanos < 0 ? writeWake : r.nanos;
    }

    private void sleepUntil(long until, long now) {
        // Dekker pairing with wake(): a shorter wait armed after this point sees parkedUntil and
        // unparks; one armed before it is seen by the check below, and the next turn picks it up.
        parkedUntil = until;
        if (!armedBefore(until)) LockSupport.parkNanos(this, until - now);
        parkedUntil = Long.MAX_VALUE;
    }

    /** Fires the side whose deadline passed and closes the connection; {@code false} when its wait ended meanwhile. */
    private boolean fire(Deadline r, Deadline w, long now) {
        boolean fired = (r != null && r.nanos - now <= 0 && read.compareAndSet(r, FIRED))
                || (w != null && w.nanos - now <= 0 && write.compareAndSet(w, FIRED));
        if (fired) {
            try {
                closeable.close();
            } catch (IOException _) {
                // already closing
            }
        }
        return fired;
    }

    /** Whether a side holds a deadline, or a write its next probe, earlier than {@code until}. */
    private boolean armedBefore(long until) {
        Deadline r = read.get();
        Deadline w = write.get();
        return (r != null && r != FIRED && r.nanos - until < 0) || (w != null && w != FIRED && w.wakeAt() - until < 0);
    }

    /** Ends the watchdog, if any; the connection closes on its own. */
    void stop() {
        stopped = true;
        Thread t = thread.get();
        if (t != null) LockSupport.unpark(t);
    }
}
