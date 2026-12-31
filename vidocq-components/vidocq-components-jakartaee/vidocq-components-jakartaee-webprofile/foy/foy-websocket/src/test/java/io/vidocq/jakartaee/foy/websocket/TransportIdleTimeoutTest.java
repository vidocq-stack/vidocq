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
package io.vidocq.jakartaee.foy.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.foy.websocket.TestSessions.Recorder;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;

/**
 * BUG-20261210-52: an idle timeout the application sets reaches the transport, so that the transport's own bound
 * (Chappe's 60 seconds) neither ends the session before a longer timeout nor outlives one the application removed.
 * The transport gets twice the timeout and 10 seconds: its ping, at half its bound, comes after the session's timer
 * closed the session, so a timeout the application sets still sends no ping. The container's own default keeps the
 * transport's bound, within which pings keep a live peer open.
 */
class TransportIdleTimeoutTest {

    /** How long a session stays quiet before its timeout is set: a measured wait, the assertions bracket it. */
    private static final Duration QUIET = Duration.ofMillis(50);

    private final FakePeer peer = new FakePeer();

    private static FoyServerContainer container() {
        return new FoyServerContainer(OriginPolicy.parse(null), null);
    }

    @Test
    void theContainersOwnDefaultKeepsTheTransportsBound() {
        TestSessions.open(new Recorder(s -> { }), peer);

        assertNull(peer.idleTimeout(), "the transport keeps its own bound");
    }

    @Test
    void aContextParameterWithNoTimeoutKeepsTheTransportsBound() {
        var container = new FoyServerContainer(OriginPolicy.parse(null), null, new SessionLimits(0, 10_000, 16L << 20));
        FoySession session = TestSessions.session(container, new Recorder(s -> { }));
        session.onOpen(peer);

        assertEquals(0, session.getMaxIdleTimeout());
        assertNull(peer.idleTimeout(), "the operator's setting is the container's own: the transport keeps its bound");
    }

    /**
     * Asserts that the transport got the bound of a {@code millis} timeout on a session quiet at most since
     * {@code startNanos}: twice the timeout and 10 seconds, plus twice that quiet time.
     */
    private void assertTransportBound(long millis, long startNanos) {
        Duration bound = peer.idleTimeout();
        Duration least = Duration.ofMillis(millis).multipliedBy(2).plusSeconds(10);
        Duration most = FoySession.transportIdleTimeout(millis, System.nanoTime() - startNanos);
        assertTrue(bound.compareTo(least) >= 0 && bound.compareTo(most) <= 0,
                () -> bound + " is not between " + least + " and " + most);
    }

    @Test
    void aTimeoutTheApplicationSetsReachesTheTransport() {
        long start = System.nanoTime();
        FoySession session = TestSessions.open(new Recorder(s -> { }), peer);

        session.setMaxIdleTimeout(600_000);

        assertTransportBound(600_000, start);
        assertTrue(peer.idleTimeout().compareTo(Duration.ofMinutes(20)) > 0, "not bounded by the transport's 60 s");
    }

    @Test
    void theTransportsBoundOfTheLongestTimeoutDoesNotOverflow() {
        assertEquals(Duration.ofMillis(Long.MAX_VALUE).multipliedBy(2).plusSeconds(10),
                FoySession.transportIdleTimeout(Long.MAX_VALUE, 0));
        assertEquals(Duration.ofMillis(Long.MAX_VALUE).plusNanos(Long.MAX_VALUE).multipliedBy(2).plusSeconds(10),
                FoySession.transportIdleTimeout(Long.MAX_VALUE, Long.MAX_VALUE));
    }

    @Test
    void theQuietTimeAtTheCallWidensTheTransportsBoundTwice() {
        assertEquals(Duration.ofSeconds(2 * (30 + 7) + 10L),
                FoySession.transportIdleTimeout(30_000, Duration.ofSeconds(7).toNanos()));
        assertEquals(Duration.ofSeconds(70), FoySession.transportIdleTimeout(30_000, -1),
                "a negative quiet time counts as none");
    }

    /**
     * A timeout set on a session already quiet counts, in the session, from the call, and in the transport, from its
     * last activity: the transport's bound grows by twice that quiet time, so neither its ping nor its expiry comes
     * before the session's own deadline.
     */
    @Test
    void aTimeoutSetOnAQuietSessionWidensTheTransportsBoundByTheQuietTime() {
        FoySession session = TestSessions.open(new Recorder(s -> { }), peer);
        session.onPong(ByteBuffer.wrap(new byte[] {1}));
        long afterTheFrame = System.nanoTime();
        LockSupport.parkNanos(QUIET.toNanos());
        long beforeTheCall = System.nanoTime();

        session.setMaxIdleTimeout(1_000);

        long quietAtLeast = beforeTheCall - afterTheFrame;
        assertTrue(peer.idleTimeout().compareTo(FoySession.transportIdleTimeout(1_000, quietAtLeast)) >= 0,
                () -> peer.idleTimeout() + " does not count the " + quietAtLeast + " ns the session was quiet");
    }

    /** A timeout set again does not restart the quiet time: only a frame in or out does. */
    @Test
    void anIdleTimeoutSetAgainDoesNotCountAsAFrame() {
        FoySession session = TestSessions.open(new Recorder(s -> { }), peer);
        session.setMaxIdleTimeout(600_000);
        long afterTheFirstCall = System.nanoTime();
        LockSupport.parkNanos(QUIET.toNanos());
        long beforeTheSecondCall = System.nanoTime();

        session.setMaxIdleTimeout(600_000);

        long quietAtLeast = beforeTheSecondCall - afterTheFirstCall;
        assertTrue(peer.idleTimeout().compareTo(FoySession.transportIdleTimeout(600_000, quietAtLeast)) >= 0,
                () -> peer.idleTimeout() + " restarted the quiet time at the previous call");
    }

    @Test
    void noTimeoutLiftsTheTransportsBound() {
        long start = System.nanoTime();
        FoySession session = TestSessions.open(new Recorder(s -> { }), peer);

        session.setMaxIdleTimeout(0);
        assertEquals(Duration.ZERO, peer.idleTimeout());

        session.setMaxIdleTimeout(30_000);
        assertTransportBound(30_000, start);

        session.setMaxIdleTimeout(-5);
        assertEquals(Duration.ZERO, peer.idleTimeout(), "a negative timeout is none too");
    }

    @Test
    void aTimeoutSetBeforeTheOpenReachesTheTransportAtTheOpen() {
        long start = System.nanoTime();
        FoySession session = TestSessions.session(new Recorder(s -> { }));
        session.setMaxIdleTimeout(300_000);
        assertNull(peer.idleTimeout(), "no transport before the open");

        session.onOpen(peer);

        assertTransportBound(300_000, start);
    }

    @Test
    void aDefaultTheApplicationSetsOnTheContainerReachesTheTransport() {
        FoyServerContainer container = container();
        container.setDefaultMaxSessionIdleTimeout(0);
        FoySession session = TestSessions.session(container, new Recorder(s -> { }));

        session.onOpen(peer);

        assertEquals(Duration.ZERO, peer.idleTimeout());
    }
}
