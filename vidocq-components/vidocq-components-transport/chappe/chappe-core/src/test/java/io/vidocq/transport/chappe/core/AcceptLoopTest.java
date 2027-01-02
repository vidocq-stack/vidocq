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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketOption;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.spi.SelectorProvider;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The accept loop with a scripted listener and scripted accepted sockets: no socket, no real clock, no sleep.
 * BUG-20261206-111 (a socket whose setup fails is closed) and BUG-20261206-112 (a failing {@code accept()} backs off
 * and logs once per episode, again every five minutes while it lasts).
 */
@Timeout(30)
class AcceptLoopTest {

    private static final int SO_TIMEOUT = 30_000;

    private final List<Long> pauses = new ArrayList<>();
    private final List<SocketChannel> dispatched = new ArrayList<>();
    private final List<Runnable> endings = new ArrayList<>();

    /** The remote address of a scripted socket whose address cannot be read: a connection already reset. */
    private static final SocketAddress UNREADABLE = UnixDomainSocketAddress.of("unreadable");

    private final RecordingLogger log = new RecordingLogger();
    private final AtomicBoolean running = new AtomicBoolean(true);

    /** The loop's clock, in nanoseconds: only a pause moves it. */
    private final AtomicLong clock = new AtomicLong();

    /** The step of the setup of an accepted socket that fails. */
    enum FailingStep {
        TCP_NODELAY,
        SO_TIMEOUT,
        TCP_NODELAY_UNCHECKED
    }

    @ParameterizedTest
    @EnumSource(FailingStep.class)
    void anAcceptedSocketWhoseSetupFailsIsClosedAndTheLoopGoesOn(FailingStep step) {
        var broken = new ScriptedSocket(step);
        var healthy = new ScriptedSocket(null);
        var listener = new ScriptedListener(broken, healthy);

        loop(listener).run();

        assertFalse(broken.isOpen(), "the socket whose setup failed must be closed");
        assertEquals(List.of(healthy), dispatched, "only the healthy socket is dispatched");
        assertTrue(healthy.isOpen());
        assertEquals(SO_TIMEOUT, healthy.soTimeout);
        assertEquals(List.of(), pauses, "a failed setup is the client's: no pause");
        assertEquals(0, log.count(System.Logger.Level.WARNING), "a failed setup is the client's: no WARNING");
        assertEquals(3, listener.accepts, "accepted both sockets, then saw the listener closed");
    }

    @Test
    void aFailingAcceptBacksOffUpToABoundAndStartsAgainOnceItSucceeds() {
        var first = new ScriptedSocket(null);
        var second = new ScriptedSocket(null);
        var script = new ArrayList<Object>();
        for (int i = 0; i < 8; i++) {
            script.add(new IOException("Too many open files"));
        }
        script.add(first);
        script.add(new IOException("Too many open files"));
        script.add(new IOException("Too many open files"));
        script.add(second);
        var listener = new ScriptedListener(script.toArray());

        loop(listener).run();

        assertEquals(List.of(50L, 100L, 200L, 400L, 800L, 1000L, 1000L, 1000L, 50L, 100L), pauses);
        assertEquals(List.of(first, second), dispatched);
        assertEquals(2, log.count(System.Logger.Level.WARNING), "one WARNING per episode");
        assertEquals(8, log.count(System.Logger.Level.DEBUG), "the next failures of an episode at DEBUG");
        assertEquals(
                List.of("Accept recovered after 8 failed calls", "Accept recovered after 2 failed calls"),
                log.messages(System.Logger.Level.INFO));
        var warning = log.entries.stream()
                .filter(e -> e.level() == System.Logger.Level.WARNING)
                .findFirst()
                .orElseThrow();
        assertEquals("Too many open files", warning.thrown().getMessage());
    }

    @Test
    void anInterruptDuringAPauseEndsTheLoop() throws InterruptedException {
        var listener = new ScriptedListener(new IOException("Too many open files"), new ScriptedSocket(null));
        var pausing = new CountDownLatch(1);
        var interruptedAfterwards = new AtomicBoolean();
        AcceptLoop.Pause blockUntilInterrupted = _ -> {
            pausing.countDown();
            new CountDownLatch(1).await();
        };
        var acceptLoop = new AcceptLoop(
                listener, SO_TIMEOUT, running::get, this::dispatch, blockUntilInterrupted, clock::get, log);
        var thread = Thread.ofVirtual().start(() -> {
            acceptLoop.run();
            interruptedAfterwards.set(Thread.currentThread().isInterrupted());
        });

        assertTrue(pausing.await(10, TimeUnit.SECONDS), "the loop pauses after the failed accept()");
        thread.interrupt();
        assertTrue(thread.join(java.time.Duration.ofSeconds(10)), "the loop ends when interrupted in its pause");

        assertEquals(1, listener.accepts, "no accept() after the interrupt");
        assertEquals(List.of(), dispatched);
        assertTrue(interruptedAfterwards.get(), "the interrupt status is kept");
    }

    @Test
    void aFailedAcceptWhileStoppingEndsTheLoopWithoutAWarning() {
        var listener = new ScriptedListener(new IOException("Bad file descriptor"));
        listener.onAccept = () -> running.set(false);

        loop(listener).run();

        assertEquals(1, listener.accepts);
        assertEquals(List.of(), pauses);
        assertEquals(List.of(), log.entries);
    }

    @Test
    void aClosedListenerEndsTheLoop() {
        var listener = new ScriptedListener(new ClosedChannelException(), new ScriptedSocket(null));

        loop(listener).run();

        assertEquals(1, listener.accepts);
        assertEquals(List.of(), pauses);
        assertEquals(List.of(), log.entries);
    }

    @Test
    void aDispatcherThatRefusesEndsTheLoop() {
        var listener = new ScriptedListener(new ScriptedSocket(null), new ScriptedSocket(null));
        var acceptLoop =
                new AcceptLoop(listener, SO_TIMEOUT, running::get, (_, _) -> false, this::pause, clock::get, log);

        acceptLoop.run();

        assertEquals(1, listener.accepts);
    }

    @Test
    void aDispatcherThatThrowsDropsTheSocketAndTheLoopGoesOn() {
        var refused = new ScriptedSocket(null);
        var next = new ScriptedSocket(null);
        var listener = new ScriptedListener(refused, next);
        AcceptLoop.Dispatcher failingOnce = (accepted, ended) -> {
            if (accepted.equals(refused)) {
                throw new IllegalStateException("cannot dispatch");
            }
            return dispatch(accepted, ended);
        };

        new AcceptLoop(listener, SO_TIMEOUT, running::get, failingOnce, this::pause, clock::get, log).run();

        assertFalse(refused.isOpen(), "the socket that could not be dispatched must be closed");
        assertEquals(List.of(next), dispatched, "the loop goes on after a failed dispatch");
        assertEquals(List.of(), pauses, "a failed dispatch is not a failed accept(): no pause");
        var warning = log.entries.stream()
                .filter(e -> e.level() == System.Logger.Level.WARNING)
                .toList();
        assertEquals(1, warning.size());
        assertEquals("cannot dispatch", warning.getFirst().thrown().getMessage());
    }

    /** An Error no longer ends the loop: the socket is closed, the error logged, a pause taken, and the next one accepted. */
    @Test
    void aDispatcherThatThrowsAnErrorDropsTheSocketAndTheLoopGoesOnAfterAPause() {
        var refused = new ScriptedSocket(null);
        var next = new ScriptedSocket(null);
        var listener = new ScriptedListener(refused, next);
        AcceptLoop.Dispatcher failingOnce = (accepted, ended) -> {
            if (accepted.equals(refused)) {
                throw new OutOfMemoryError("heap is full");
            }
            return dispatch(accepted, ended);
        };

        new AcceptLoop(listener, SO_TIMEOUT, running::get, failingOnce, this::pause, clock::get, log).run();

        assertFalse(refused.isOpen(), "the socket that could not be dispatched must be closed");
        assertEquals(List.of(next), dispatched, "the loop goes on after an error of the dispatcher");
        assertEquals(List.of(AcceptLoop.FIRST_PAUSE_MILLIS), pauses, "as for a failed accept(): one pause");
        var warning = log.entries.stream()
                .filter(e -> e.level() == System.Logger.Level.WARNING)
                .toList();
        assertEquals(1, warning.size());
        assertEquals("heap is full", warning.getFirst().thrown().getMessage());
    }

    @Test
    void anUncheckedFailureOfAcceptIsAFailedAccept() {
        var socket = new ScriptedSocket(null);
        var listener = new ScriptedListener(new IllegalStateException("accept broke"), socket);

        loop(listener).run();

        assertEquals(List.of(50L), pauses, "paused like after any failed accept()");
        assertEquals(List.of(socket), dispatched, "the loop goes on");
        assertEquals(1, log.count(System.Logger.Level.WARNING));
        assertEquals(List.of("Accept recovered after 1 failed calls"), log.messages(System.Logger.Level.INFO));
    }

    @Test
    void anEpisodeThatLastsRepeatsItsWarningEveryFiveMinutes() {
        var script = new ArrayList<Object>();
        for (int i = 0; i < 700; i++) {
            script.add(new IOException("Too many open files"));
        }
        var listener = new ScriptedListener(script.toArray());

        loop(listener).run();

        // Failure n (n >= 6) comes 1.55 s + (n - 6) s into the episode: the 305th (300.55 s) is the first at 300 s or
        // more after the first WARNING, the 605th (600.55 s) the first at 300 s or more after the second.
        var warnings = log.entries.stream()
                .filter(e -> e.level() == System.Logger.Level.WARNING)
                .toList();
        assertEquals(3, warnings.size(), () -> "warnings: " + warnings);
        assertEquals(
                "Accept still failing: 305 failed calls in 300 s",
                warnings.get(1).message());
        assertEquals(
                "Accept still failing: 605 failed calls in 600 s",
                warnings.get(2).message());
        assertEquals("Too many open files", warnings.get(2).thrown().getMessage());
        assertEquals(697, log.count(System.Logger.Level.DEBUG));
        assertEquals(700, pauses.size());
    }

    @Test
    void atTheLimitTheLoopWaitsForASlotWithoutCallingAccept() throws InterruptedException {
        var first = new ScriptedSocket(null);
        var second = new ScriptedSocket(null);
        var listener = new ScriptedListener(first, second);
        var slots = new ConnectionSlots(1);
        var thread = Thread.ofVirtual().start(loop(listener).limitedBy(slots));

        awaitWaiting(thread, slots);
        assertEquals(1, listener.accepts, "no accept() while every slot is taken");
        assertEquals(1, slots.taken());
        assertEquals(
                List.of("maxConnections reached (1): no connection is accepted until one ends;"
                        + " logged at most once a minute"),
                log.messages(System.Logger.Level.WARNING));

        slots.giveBack(null); // the first connection ends
        awaitWaiting(thread, slots); // the second one took the slot: at the limit again
        assertEquals(2, listener.accepts);
        assertEquals(1, log.count(System.Logger.Level.WARNING), "at most one WARNING a minute");

        thread.interrupt(); // stop() interrupts the loop
        assertTrue(thread.join(java.time.Duration.ofSeconds(10)), "the loop ends when interrupted at the limit");
        assertEquals(List.of(first, second), dispatched);
        assertEquals(1, slots.taken(), "the second connection still holds its slot");
    }

    @Test
    void atTheLimitTheLongestIdleConnectionIsClosedInsteadOfWaiting() {
        var accepted = new ScriptedSocket(null);
        var slots = new ConnectionSlots(1);
        assertTrue(slots.tryTake(null)); // an idle keep-alive connection holds the only slot
        var evictions = new java.util.concurrent.atomic.AtomicInteger();

        loop(new ScriptedListener(accepted))
                .evictingWith(() -> {
                    evictions.incrementAndGet();
                    slots.giveBack(null); // the closed connection ends and gives its slot back
                    return true;
                })
                .limitedBy(slots)
                .run();

        // once for the connection accepted, once more before the loop waits for a next one that never comes
        assertEquals(2, evictions.get());
        assertEquals(List.of(accepted), dispatched, "the new connection was accepted without waiting for an end");
    }

    @Test
    void theLoopLooksAgainForAnIdleConnectionWhileNoneIsIdle() {
        var accepted = new ScriptedSocket(null);
        var slots = new ConnectionSlots(1);
        assertTrue(slots.tryTake(null));
        var looks = new java.util.concurrent.atomic.AtomicInteger();

        loop(new ScriptedListener(accepted))
                .evictingWith(() -> {
                    if (looks.incrementAndGet() < 3) return false; // every connection is serving a request
                    slots.giveBack(null);
                    return true;
                })
                .limitedBy(slots)
                .run();

        assertEquals(4, looks.get(), "three looks for the connection accepted, one for the next one");
        assertEquals(List.of(accepted), dispatched);
    }

    @Test
    void aLoopWithoutAnEvictorStillWaitsForAnEnd() throws InterruptedException {
        var listener = new ScriptedListener(new ScriptedSocket(null));
        var slots = new ConnectionSlots(1);
        assertTrue(slots.tryTake(null));
        var thread = Thread.ofVirtual().start(loop(listener).evictingWith(null).limitedBy(slots));

        awaitWaiting(thread, slots);
        assertEquals(0, listener.accepts);
        thread.interrupt();
        assertTrue(thread.join(java.time.Duration.ofSeconds(10)));
    }

    @Test
    void theLimitWarningComesBackAMinuteLater() throws InterruptedException {
        var listener = new ScriptedListener(new ScriptedSocket(null), new ScriptedSocket(null));
        var slots = new ConnectionSlots(1);
        var thread = Thread.ofVirtual().start(loop(listener).limitedBy(slots));

        awaitWaiting(thread, slots);
        clock.addAndGet(AcceptLoop.LIMIT_WARNING_INTERVAL_NANOS);
        slots.giveBack(null);
        awaitWaiting(thread, slots);
        thread.interrupt();
        assertTrue(thread.join(java.time.Duration.ofSeconds(10)));

        assertEquals(2, log.count(System.Logger.Level.WARNING));
    }

    @Test
    void aSlotIsGivenBackOnEveryPathButAConnectionHandedOver() {
        var brokenSetup = new ScriptedSocket(FailingStep.TCP_NODELAY);
        var notDispatched = new ScriptedSocket(null);
        var served = new ScriptedSocket(null);
        var listener = new ScriptedListener(new IOException("Too many open files"), brokenSetup, notDispatched, served);
        AcceptLoop.Dispatcher failingOnce = (accepted, ended) -> {
            if (accepted.equals(notDispatched)) throw new IllegalStateException("cannot dispatch");
            return dispatch(accepted, ended);
        };
        var slots = new ConnectionSlots(2);

        new AcceptLoop(listener, SO_TIMEOUT, running::get, failingOnce, this::pause, clock::get, log)
                .limitedBy(slots)
                .run();

        assertEquals(List.of(served), dispatched);
        assertEquals(1, slots.taken(), "only the connection handed over holds a slot");
    }

    @Test
    void aSlotIsGivenBackWhenTheDispatcherRefuses() {
        var listener = new ScriptedListener(new ScriptedSocket(null));
        var slots = new ConnectionSlots(1);

        new AcceptLoop(listener, SO_TIMEOUT, running::get, (_, _) -> false, this::pause, clock::get, log)
                .limitedBy(slots)
                .run();

        assertEquals(0, slots.taken());
    }

    @Test
    void anAddressPastItsLimitIsClosedAtOnceWithOneWarningAMinute() {
        var host = new InetSocketAddress("192.0.2.1", 40_000);
        var first = new ScriptedSocket(null, host);
        var second = new ScriptedSocket(null, host);
        var third = new ScriptedSocket(null, host);
        var other = new ScriptedSocket(null, new InetSocketAddress("198.51.100.7", 40_000));
        var listener = new ScriptedListener(first, second, third, other);
        var slots = new ConnectionSlots(10, 1, ConnectionSlots.NO_EXEMPTION);

        loop(listener).limitedBy(slots).run();

        assertEquals(List.of(first, other), dispatched, "the address keeps one connection, the other one gets in");
        assertFalse(second.isOpen(), "closed at once");
        assertFalse(third.isOpen(), "closed at once");
        assertEquals(2, slots.taken(), "a refused connection takes no slot");
        assertEquals(
                List.of("maxConnectionsPerAddress reached (1) by 192.0.2.1: its new connections are closed at once;"
                        + " logged at most once a minute"),
                log.messages(System.Logger.Level.WARNING));
        assertEquals(0, log.count(System.Logger.Level.DEBUG), "no line per refused connection");

        endings.getFirst().run(); // the first connection ends
        endings.getFirst().run(); // a second call changes nothing
        assertEquals(1, slots.taken());
        assertEquals(0, slots.taken(slots.peerOf(host)));
    }

    @Test
    void aConnectionOfAKnownAddressWhoseSetupFailsGivesItsAddressSlotBack() {
        var host = new InetSocketAddress("192.0.2.1", 40_000);
        var broken = new ScriptedSocket(FailingStep.TCP_NODELAY, host);
        var notDispatched = new ScriptedSocket(null, host);
        var served = new ScriptedSocket(null, host);
        var listener = new ScriptedListener(broken, notDispatched, served);
        AcceptLoop.Dispatcher failingOnce = (accepted, ended) -> {
            if (accepted.equals(notDispatched)) throw new IllegalStateException("cannot dispatch");
            return dispatch(accepted, ended);
        };
        var slots = new ConnectionSlots(10, 1, ConnectionSlots.NO_EXEMPTION);

        new AcceptLoop(listener, SO_TIMEOUT, running::get, failingOnce, this::pause, clock::get, log)
                .limitedBy(slots)
                .run();

        assertEquals(List.of(served), dispatched, "each failure gave the address its one slot back");
        assertEquals(1, slots.taken(slots.peerOf(host)));
        assertEquals(1, slots.taken());
    }

    @Test
    void aSocketWhoseAddressFailsOrIsNotAnIpAddressIsCountedAgainstTheServerLimitOnly() {
        var unreadable = new ScriptedSocket(null, UNREADABLE);
        var alsoUnreadable = new ScriptedSocket(null, UNREADABLE);
        var unixDomain = new ScriptedSocket(null, UnixDomainSocketAddress.of("client.sock"));
        var slots = new ConnectionSlots(10, 1, ConnectionSlots.NO_EXEMPTION);

        loop(new ScriptedListener(unreadable, alsoUnreadable, unixDomain))
                .limitedBy(slots)
                .run();

        assertEquals(List.of(unreadable, alsoUnreadable, unixDomain), dispatched);
        assertEquals(3, slots.taken());
        assertEquals(0, slots.addressesCounted());
    }

    @Test
    void anExemptAddressIsNeverRefused() {
        var proxy = new InetSocketAddress("10.0.0.5", 40_000);
        var first = new ScriptedSocket(null, proxy);
        var second = new ScriptedSocket(null, proxy);
        var slots = new ConnectionSlots(10, 1, address -> address.equals(proxy.getAddress()));

        loop(new ScriptedListener(first, second)).limitedBy(slots).run();

        assertEquals(List.of(first, second), dispatched);
        assertEquals(0, log.count(System.Logger.Level.WARNING));
    }

    @Test
    void theWarningOfAnIpv6ClientNamesItsSlash64() {
        var host = new InetSocketAddress("2001:db8:1:2::1", 40_000);
        var sameSite = new InetSocketAddress("2001:db8:1:2::77", 40_000);
        var listener = new ScriptedListener(new ScriptedSocket(null, host), new ScriptedSocket(null, sameSite));
        var slots = new ConnectionSlots(10, 1, ConnectionSlots.NO_EXEMPTION);

        loop(listener).limitedBy(slots).run();

        assertEquals(
                List.of("maxConnectionsPerAddress reached (1) by 2001:db8:1:2::/64: its new connections are"
                        + " closed at once; logged at most once a minute"),
                log.messages(System.Logger.Level.WARNING));
    }

    @Test
    void theWarningOfAnIpv6PrefixCeilingNamesThePrefix() {
        var host = new InetSocketAddress("2001:db8:1:200::1", 40_000);
        var sameSlash56 = new InetSocketAddress("2001:db8:1:201::1", 40_000);
        var listener = new ScriptedListener(new ScriptedSocket(null, host), new ScriptedSocket(null, sameSlash56));
        var slots = new ConnectionSlots(
                10,
                5,
                ConnectionSlots.NO_EXEMPTION,
                new io.vidocq.transport.chappe.api.ConnectionShares(1, -1, 100, 10));

        loop(listener).limitedBy(slots).run();

        assertEquals(1, slots.taken());
        assertEquals(
                List.of("maxConnectionsPerIpv6Prefix56 reached (1) by 2001:db8:1:200::/56: its new connections are"
                        + " closed at once; logged at most once a minute"),
                log.messages(System.Logger.Level.WARNING));
    }

    @Test
    void theWarningPerAddressComesBackAMinuteLater() {
        var host = new InetSocketAddress("192.0.2.1", 40_000);
        var script = new ArrayList<Object>();
        script.add(new ScriptedSocket(null, host));
        script.add(new ScriptedSocket(null, host));
        script.add(new IOException("Too many open files")); // its pause moves the clock
        script.add(new ScriptedSocket(null, host));
        var listener = new ScriptedListener(script.toArray());
        var slots = new ConnectionSlots(10, 1, ConnectionSlots.NO_EXEMPTION);
        AcceptLoop.Pause aMinute = _ -> clock.addAndGet(AcceptLoop.LIMIT_WARNING_INTERVAL_NANOS);

        new AcceptLoop(listener, SO_TIMEOUT, running::get, this::dispatch, aMinute, clock::get, log)
                .limitedBy(slots)
                .run();

        assertEquals(
                2,
                log.messages(System.Logger.Level.WARNING).stream()
                        .filter(m -> m.startsWith("maxConnectionsPerAddress reached"))
                        .count());
    }

    @Test
    void aSocketWhoseAddressCannotBeReadIsCountedAgainstTheServerLimitOnly() {
        var unknown = new ScriptedSocket(null);
        var alsoUnknown = new ScriptedSocket(null);
        var slots = new ConnectionSlots(10, 1, ConnectionSlots.NO_EXEMPTION);

        loop(new ScriptedListener(unknown, alsoUnknown)).limitedBy(slots).run();

        assertEquals(List.of(unknown, alsoUnknown), dispatched);
        assertEquals(2, slots.taken());
    }

    /** Waits up to 10 s for the loop on {@code thread} to wait for a slot of {@code slots}. */
    private static void awaitWaiting(Thread thread, ConnectionSlots slots) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!slots.awaited()) {
            assertTrue(thread.isAlive(), "the loop ended instead of waiting");
            assertTrue(System.nanoTime() < deadline, "the loop never waited: " + thread.getState());
            thread.join(java.time.Duration.ofMillis(5)); // returns at once if the thread ends
        }
    }

    private AcceptLoop loop(ScriptedListener listener) {
        return new AcceptLoop(listener, SO_TIMEOUT, running::get, this::dispatch, this::pause, clock::get, log);
    }

    /** Records the pause and moves the clock: the loop never really waits. */
    private void pause(long millis) {
        pauses.add(millis);
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
    }

    private boolean dispatch(SocketChannel accepted, Runnable ended) {
        dispatched.add(accepted);
        endings.add(ended);
        return true;
    }

    /** A listener that returns or throws what its script says, then reports itself closed. */
    private static final class ScriptedListener extends ServerSocketChannel {

        private final Deque<Object> script;
        private Runnable onAccept = () -> {};
        private int accepts;

        ScriptedListener(Object... script) {
            super(SelectorProvider.provider());
            this.script = new ArrayDeque<>(List.of(script));
        }

        @Override
        public SocketChannel accept() throws IOException {
            accepts++;
            onAccept.run();
            Object next = script.poll();
            if (next == null) {
                throw new AsynchronousCloseException();
            }
            if (next instanceof IOException e) {
                throw e;
            }
            if (next instanceof RuntimeException e) {
                throw e;
            }
            return (SocketChannel) next;
        }

        @Override
        public ServerSocketChannel bind(SocketAddress local, int backlog) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> ServerSocketChannel setOption(SocketOption<T> name, T value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T getOption(SocketOption<T> name) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Set<SocketOption<?>> supportedOptions() {
            return Set.of();
        }

        @Override
        public ServerSocket socket() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SocketAddress getLocalAddress() {
            return null;
        }

        @Override
        protected void implCloseSelectableChannel() {
            // nothing to release
        }

        @Override
        protected void implConfigureBlocking(boolean block) {
            // always blocking
        }
    }

    /** An accepted socket that fails one step of its setup, or none. */
    private static class ScriptedSocket extends SocketChannel {

        private final FailingStep failing;
        private final SocketAddress remote;
        private int soTimeout = -1;

        ScriptedSocket(FailingStep failing) {
            this(failing, null);
        }

        ScriptedSocket(FailingStep failing, SocketAddress remote) {
            super(SelectorProvider.provider());
            this.failing = failing;
            this.remote = remote;
        }

        @Override
        protected void implConfigureBlocking(boolean block) {
            // an accepted socket is already blocking: configureBlocking(true) does not get here
        }

        @Override
        public <T> SocketChannel setOption(SocketOption<T> name, T value) throws IOException {
            if (failing == FailingStep.TCP_NODELAY) {
                // what macOS answers for a connection reset before accept() returned
                throw new SocketException("Invalid argument");
            }
            if (failing == FailingStep.TCP_NODELAY_UNCHECKED) {
                throw new UnsupportedOperationException("TCP_NODELAY");
            }
            return this;
        }

        @Override
        public Socket socket() {
            return new Socket() {
                @Override
                public void setSoTimeout(int timeout) throws SocketException {
                    if (failing == FailingStep.SO_TIMEOUT) {
                        throw new SocketException("Socket is closed");
                    }
                    soTimeout = timeout;
                }
            };
        }

        @Override
        protected void implCloseSelectableChannel() {
            // nothing to release
        }

        @Override
        public SocketChannel bind(SocketAddress local) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T getOption(SocketOption<T> name) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Set<SocketOption<?>> supportedOptions() {
            return Set.of();
        }

        @Override
        public SocketChannel shutdownInput() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SocketChannel shutdownOutput() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isConnected() {
            return isOpen();
        }

        @Override
        public boolean isConnectionPending() {
            return false;
        }

        @Override
        public boolean connect(SocketAddress remote) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean finishConnect() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SocketAddress getRemoteAddress() throws IOException {
            if (UNREADABLE.equals(remote)) throw new ClosedChannelException();
            return remote;
        }

        @Override
        public int read(ByteBuffer dst) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int write(ByteBuffer src) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SocketAddress getLocalAddress() {
            return null;
        }
    }

    /** Records every call, whatever its level. */
    private static final class RecordingLogger implements System.Logger {

        record Entry(Level level, String message, Throwable thrown) {}

        private final List<Entry> entries = new CopyOnWriteArrayList<>();

        long count(Level level) {
            return entries.stream().filter(e -> e.level() == level).count();
        }

        List<String> messages(Level level) {
            return entries.stream()
                    .filter(e -> e.level() == level)
                    .map(Entry::message)
                    .toList();
        }

        @Override
        public String getName() {
            return "test";
        }

        @Override
        public boolean isLoggable(Level level) {
            return true;
        }

        @Override
        public void log(Level level, Supplier<String> msgSupplier) {
            entries.add(new Entry(level, msgSupplier.get(), null));
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) {
            entries.add(new Entry(level, msg, thrown));
        }

        @Override
        public void log(Level level, ResourceBundle bundle, String format, Object... params) {
            entries.add(new Entry(level, format, null));
        }
    }
}
