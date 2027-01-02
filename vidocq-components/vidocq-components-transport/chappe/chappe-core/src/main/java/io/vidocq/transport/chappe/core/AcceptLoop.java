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
package io.vidocq.transport.chappe.core;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import io.vidocq.transport.chappe.api.ServerConfig;

/**
 * The accept loop of a {@link ChappeServer}: accepts the connections of a blocking listener, sets each one up and
 * hands it to a {@link Dispatcher}, until the listener is closed, the thread is interrupted or the dispatcher refuses.
 *
 * <h2>A connection whose setup fails</h2>
 * A failure of {@code configureBlocking}, {@code TCP_NODELAY} or {@code SO_TIMEOUT} on an accepted socket (macOS fails
 * {@code setOption} with {@code EINVAL} on a connection reset before {@code accept()} returned) is the client's: the
 * socket is closed, the failure logged at {@code DEBUG}, and the loop accepts the next one at once. Such a socket used
 * to stay open, one descriptor per reset connection (BUG-20261206-111).
 *
 * <h2>A failing {@code accept()}</h2>
 * When {@code accept()} itself fails, out of descriptors ({@code EMFILE}, {@code ENFILE}) or out of kernel memory, a
 * new call fails the same way until something is freed. The loop pauses before it calls again, {@value
 * #FIRST_PAUSE_MILLIS} ms after the first failure, twice as long after each next one, at most {@value
 * #MAX_PAUSE_MILLIS} ms, and starts from {@value #FIRST_PAUSE_MILLIS} ms again once a call succeeds, similar to
 * Tomcat's acceptor. It logs the first failure of such an episode at {@code WARNING}, again at {@code WARNING} every
 * five minutes while the episode lasts, the other failures at {@code DEBUG}, and the end of the episode at {@code INFO}
 * with the number of failed calls. An unchecked exception of {@code accept()} is a failure like the others. It used to
 * call {@code accept()} again at once and log a {@code WARNING} with its stack trace at each failure: a busy loop
 * flooding the log (BUG-20261206-112). A pause ends at once when the thread is interrupted, which ends the loop:
 * {@link ChappeServer#stop()} interrupts it.
 *
 * <h2>The connection limit</h2>
 * {@linkplain #limitedBy Limited} by the server's {@code maxConnections}, the loop waits for a free slot before it calls
 * {@code accept()}. At the limit it waits for a connection to end and calls nothing meanwhile: the clients wait in the
 * listener's backlog, served once a slot is free, rather than being accepted and closed at once, which would fail
 * every client of a short burst past the limit. The first time, then at most once a minute, a {@code WARNING} says so.
 * An accepted connection takes a slot; the loop gives it back when its setup fails or the dispatcher does not take the
 * connection, and the connection the dispatcher took gives it back when it ends (BUG-20261210-81).
 *
 * <h2>The connection limit per client address</h2>
 * A client address ({@link ConnectionSlots#peerOf}: an IPv4 address, an IPv6 /64 prefix) that holds {@code
 * maxConnectionsPerAddress} connections already gets no slot: its new connection is closed as soon as it is accepted,
 * before its setup, and the loop accepts the next one at once. Its address is only known once it is accepted, so it
 * cannot wait in the backlog as at {@code maxConnections}, and a closed connection costs that host, not the others,
 * which keep the slots it could not take. The first time, then at most once a minute, a {@code WARNING} names the
 * address, or the /64 prefix of an IPv6 one; no line is logged for each connection closed (BUG-20261216-21). A
 * connection whose address cannot be read, or is exempt (a trusted reverse proxy), is counted against {@code
 * maxConnections} alone.
 *
 * <p>An IPv6 client is also counted under its /56 and its /48 prefixes, each with a ceiling of its own, and the
 * ceilings shrink as the server nears {@code maxConnections} ({@link ConnectionSlots}); the {@code WARNING} names the
 * ceiling that refused the connection (BUG-20270102-04).
 *
 * <h2>A connection that cannot be dispatched</h2>
 * An unchecked exception of the {@link Dispatcher} closes the connection, is logged at {@code WARNING}, and the loop
 * accepts the next one: the server must not keep running with no thread accepting. An {@link Error} (an {@link
 * OutOfMemoryError} while the heap is full, say) closes the connection being accepted and is handled as a failed {@code
 * accept()}: logged at {@code WARNING}, a pause, and the loop goes on, so that the listener is never left with nothing
 * accepting what its backlog completes (BUG-20270101-109).
 */
final class AcceptLoop implements Runnable {

    /** The pause after the first failed {@code accept()} of an episode, in milliseconds. */
    static final long FIRST_PAUSE_MILLIS = 50;

    /** The longest pause between two failed {@code accept()} calls, in milliseconds. */
    static final long MAX_PAUSE_MILLIS = 1000;

    /** How often a {@code WARNING} is repeated while {@code accept()} keeps failing, in nanoseconds. */
    static final long WARNING_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(5);

    /** Takes an accepted, set up connection. */
    @FunctionalInterface
    interface Dispatcher {
        /**
         * Hands the connection over; on {@code false} the dispatcher has closed it. On an unchecked exception the loop
         * closes it, logs a {@code WARNING} and goes on.
         *
         * @param ended to run once the connection the dispatcher took ends: gives its slot back; a second run does
         *     nothing
         * @return whether the loop goes on
         */
        boolean dispatch(SocketChannel accepted, Runnable ended);
    }

    /** Waits between two failed {@code accept()} calls; the production one is {@link Thread#sleep(long)}. */
    @FunctionalInterface
    interface Pause {
        void pause(long millis) throws InterruptedException;
    }

    private final ServerSocketChannel listener;
    private final int soTimeoutMillis;
    private final BooleanSupplier running;
    private final Dispatcher dispatcher;
    private final Pause pause;
    private final LongSupplier nanoClock;
    private final System.Logger log;

    /** The failed {@code accept()} calls of the current episode; 0 when the last call succeeded. */
    private long failures;

    /** The pause after the next failed {@code accept()}. */
    private long nextPauseMillis = FIRST_PAUSE_MILLIS;

    /** When the current episode began, and when its last {@code WARNING} was logged, on {@link #nanoClock}. */
    private long episodeStartNanos;

    private long lastWarningNanos;

    /** How often the {@code WARNING} of the connection limit may be logged, in nanoseconds. */
    static final long LIMIT_WARNING_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

    /** Closes the longest-idle keep-alive connection at the limit; none by default. */
    @FunctionalInterface
    interface IdleEvictor {
        /** @return whether a connection was closed, so that its slot is about to be free */
        boolean evictLongestIdle();
    }

    /** How long the loop waits for a slot between two looks for an idle connection to close, in milliseconds. */
    static final long EVICTION_POLL_MILLIS = 50;

    /** The longest-idle connection is closed at the limit, when set. */
    private IdleEvictor evictor;

    /** The connections handed over, against the server's {@code maxConnections}; none by default. */
    private ConnectionSlots slots = new ConnectionSlots(ServerConfig.UNLIMITED_CONNECTIONS);

    /** Whether the limit was reached once, and when its last {@code WARNING} was logged, on {@link #nanoClock}. */
    private boolean limitWarned;

    private long lastLimitWarningNanos;

    /** Whether a client address reached its limit once, and when its last {@code WARNING} was logged. */
    private boolean peerLimitWarned;

    private long lastPeerLimitWarningNanos;

    AcceptLoop(
            ServerSocketChannel listener,
            int soTimeoutMillis,
            BooleanSupplier running,
            Dispatcher dispatcher,
            Pause pause,
            LongSupplier nanoClock,
            System.Logger log) {
        this.listener = listener;
        this.soTimeoutMillis = soTimeoutMillis;
        this.running = running;
        this.dispatcher = dispatcher;
        this.pause = pause;
        this.nanoClock = nanoClock;
        this.log = log;
    }

    /**
     * Limits the connections the loop hands over to {@code slots}: it waits for a free slot before each {@code
     * accept()}, takes it for the connection accepted, and gives it back itself unless the dispatcher took the
     * connection, whose end then gives it back.
     *
     * @return this loop
     */
    AcceptLoop limitedBy(ConnectionSlots slots) {
        this.slots = slots;
        return this;
    }

    /**
     * Closes the longest-idle keep-alive connection through {@code evictor} when the loop finds no free slot, instead
     * of waiting until one ends: a connection that serves nobody gives its slot to one that will.
     *
     * @param evictor {@code null} to only wait, as by default
     * @return this loop
     */
    AcceptLoop evictingWith(IdleEvictor evictor) {
        this.evictor = evictor;
        return this;
    }

    @Override
    public void run() {
        boolean accepting = true;
        while (accepting && running.getAsBoolean()) {
            try {
                accepting = awaitFreeSlot() && acceptOne();
            } catch (Error e) { // NOSONAR java:S1181 - an Error must not end the accept loop (BUG-20270101-109)
                accepting = acceptFailed(e);
            }
        }
    }

    /**
     * Waits for a free slot before the next {@code accept()}: at the limit the loop calls none, and the clients wait in
     * the listener's backlog (BUG-20261210-81).
     *
     * @return {@code false} when the thread was interrupted while it waited: {@link ChappeServer#stop()}
     */
    private boolean awaitFreeSlot() {
        if (slots.free()) {
            return true;
        }
        long now = nanoClock.getAsLong();
        if (!limitWarned || now - lastLimitWarningNanos >= LIMIT_WARNING_INTERVAL_NANOS) {
            limitWarned = true;
            lastLimitWarningNanos = now;
            log.log(
                    System.Logger.Level.WARNING,
                    "maxConnections reached (" + slots.max() + "): no connection is accepted until one ends;"
                            + " logged at most once a minute");
        }
        try {
            if (evictor == null) {
                slots.awaitFree();
            } else {
                // A connection may go idle while the loop waits: look again until a slot is free.
                while (!slots.free()) {
                    boolean evicted = evictor.evictLongestIdle();
                    slots.awaitFree(evicted ? EVICTION_POLL_MILLIS * 2 : EVICTION_POLL_MILLIS);
                }
            }
            return true;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Accepts one connection and dispatches it; {@code false} when the loop must stop. The connection takes a slot,
     * given back on every path but a connection the dispatcher took.
     */
    private boolean acceptOne() {
        SocketChannel accepted;
        try {
            accepted = listener.accept();
        } catch (ClosedChannelException _) {
            // Closed by stop(): AsynchronousCloseException while blocked in accept(), ClosedByInterruptException
            // when interrupted, ClosedChannelException when closed between two calls.
            return false;
        } catch (IOException | RuntimeException e) {
            return acceptFailed(e);
        }
        recovered();
        InetSocketAddress remote = remoteAddress(accepted);
        Object peer = slots.peerOf(remote);
        if (!slots.tryTake(peer)) {
            refusePastPeerLimit(accepted, remote, peer);
            return true;
        }
        TakenSlot slot = new TakenSlot(slots, peer);
        try {
            if (!setUp(accepted)) {
                return true;
            }
            DispatchOutcome outcome = dispatch(accepted, slot::giveBack);
            if (outcome == DispatchOutcome.HANDED_OVER) slot.handOver();
            return outcome != DispatchOutcome.REFUSED;
        } catch (Error e) { // NOSONAR java:S1181 - closes the connection, the loop handles the error
            close(accepted); // not taken by anyone: the loop handles the error after the slot goes back
            throw e;
        } finally {
            slot.giveBackUnlessHandedOver();
        }
    }

    /** The address of the client, {@code null} when it cannot be read: a connection reset, a non-IP socket. */
    private static InetSocketAddress remoteAddress(SocketChannel accepted) {
        try {
            return accepted.getRemoteAddress() instanceof InetSocketAddress address ? address : null;
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    /**
     * Closes a connection whose client address holds {@code maxConnectionsPerAddress} connections already, with a
     * {@code WARNING} once a minute at most and nothing for each connection (BUG-20261216-21).
     */
    private void refusePastPeerLimit(SocketChannel accepted, InetSocketAddress remote, Object peer) {
        close(accepted);
        long now = nanoClock.getAsLong();
        if (!peerLimitWarned || now - lastPeerLimitWarningNanos >= LIMIT_WARNING_INTERVAL_NANOS) {
            peerLimitWarned = true;
            lastPeerLimitWarningNanos = now;
            String reached = slots.limitReached(peer);
            if (reached == null) { // a connection of the client ended since: name the limit of its address
                reached = "maxConnectionsPerAddress reached (" + slots.maxPerPeer() + ") by "
                        + ConnectionSlots.describe(remote);
            }
            log.log(
                    System.Logger.Level.WARNING,
                    reached + ": its new connections are closed at once; logged at most once a minute");
        }
    }

    /**
     * A slot the loop took for a connection it accepted: the loop gives it back, unless it handed the connection
     * over, whose end then gives it back (BUG-20261210-81), once, with its client address (BUG-20261216-21).
     */
    private static final class TakenSlot {
        private final ConnectionSlots slots;
        private final Object peer;
        private final AtomicBoolean givenBack = new AtomicBoolean();
        private boolean handedOver;

        TakenSlot(ConnectionSlots slots, Object peer) {
            this.slots = slots;
            this.peer = peer;
        }

        /** The connection went to the dispatcher, with its slot. */
        void handOver() {
            handedOver = true;
        }

        /** Gives the slot back, unless the connection took it with it. */
        void giveBackUnlessHandedOver() {
            if (!handedOver) giveBack();
        }

        /** Gives the slot back, the first time only: the connection's end may run on another thread. */
        void giveBack() {
            if (givenBack.compareAndSet(false, true)) slots.giveBack(peer);
        }
    }

    /** What became of a connection given to the dispatcher. */
    private enum DispatchOutcome {
        /** The dispatcher took it: its end gives its slot back. */
        HANDED_OVER,
        /** The dispatcher closed it and stops the loop. */
        REFUSED,
        /** The dispatcher threw: the loop closed it and goes on. */
        FAILED
    }

    /** Hands the connection to the dispatcher; closes it and goes on when the dispatcher throws. */
    private DispatchOutcome dispatch(SocketChannel accepted, Runnable ended) {
        try {
            return dispatcher.dispatch(accepted, ended) ? DispatchOutcome.HANDED_OVER : DispatchOutcome.REFUSED;
        } catch (RuntimeException e) {
            log.log(System.Logger.Level.WARNING, "Closing an accepted connection that could not be dispatched", e);
            close(accepted);
            return DispatchOutcome.FAILED;
        } catch (Error e) { // NOSONAR java:S1181 - closes the connection, the loop handles the error
            close(accepted);
            throw e; // the loop pauses, as for a failed accept()
        }
    }

    /**
     * Sets the accepted socket up; closes it when that fails, which is the client's problem, not the server's.
     *
     * @return whether it is set up
     */
    private boolean setUp(SocketChannel accepted) {
        try {
            accepted.configureBlocking(true);
            // Critical optimization for latency/throughput benchmarks
            accepted.setOption(StandardSocketOptions.TCP_NODELAY, true);
            // Configure read timeout (idle/read timeout)
            accepted.socket().setSoTimeout(soTimeoutMillis);
            return true;
        } catch (IOException | RuntimeException e) {
            log.log(System.Logger.Level.DEBUG, () -> "Closing an accepted connection whose setup failed: " + e);
            close(accepted);
            return false;
        }
    }

    /**
     * Logs a failed {@code accept()} and pauses before the next one.
     *
     * @return whether the loop goes on
     */
    private boolean acceptFailed(Throwable e) {
        if (!running.getAsBoolean()) {
            return false; // stop() is under way
        }
        failures++;
        long pauseMillis = nextPauseMillis;
        nextPauseMillis = Math.min(nextPauseMillis * 2, MAX_PAUSE_MILLIS);
        long now = nanoClock.getAsLong();
        if (failures == 1) {
            episodeStartNanos = now;
            lastWarningNanos = now;
            log.log(
                    System.Logger.Level.WARNING,
                    "Accept failed; retrying with a pause of " + FIRST_PAUSE_MILLIS + " ms up to " + MAX_PAUSE_MILLIS
                            + " ms, logged again every 5 minutes and once it recovers",
                    e);
        } else if (now - lastWarningNanos >= WARNING_INTERVAL_NANOS) {
            lastWarningNanos = now;
            log.log(
                    System.Logger.Level.WARNING,
                    "Accept still failing: " + failures + " failed calls in "
                            + TimeUnit.NANOSECONDS.toSeconds(now - episodeStartNanos) + " s",
                    e);
        } else {
            long failed = failures;
            log.log(
                    System.Logger.Level.DEBUG,
                    () -> "Accept failed again (" + failed + " in a row), pausing " + pauseMillis + " ms: " + e);
        }
        try {
            pause.pause(pauseMillis);
            return true;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Ends an episode of failed {@code accept()} calls, if one is under way. */
    private void recovered() {
        if (failures == 0) {
            return;
        }
        long failed = failures;
        failures = 0;
        nextPauseMillis = FIRST_PAUSE_MILLIS;
        log.log(System.Logger.Level.INFO, () -> "Accept recovered after " + failed + " failed calls");
    }

    private static void close(SocketChannel channel) {
        try {
            channel.close();
        } catch (IOException _) {
            // best-effort: the connection is dropped anyway
        }
    }
}
