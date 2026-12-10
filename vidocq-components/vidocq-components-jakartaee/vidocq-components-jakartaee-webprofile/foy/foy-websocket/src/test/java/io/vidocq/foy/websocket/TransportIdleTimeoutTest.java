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
package io.vidocq.foy.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.vidocq.foy.websocket.TestSessions.Recorder;

import java.time.Duration;

import org.junit.jupiter.api.Test;

/**
 * BUG-20261210-52: an idle timeout the application sets reaches the transport, so that the transport's own bound
 * (Chappe's 60 seconds) neither ends the session before a longer timeout nor outlives one the application removed.
 * The transport gets twice the timeout and 10 seconds: its ping, at half its bound, comes after the session's timer
 * closed the session, so a timeout the application sets still sends no ping. The container's own default keeps the
 * transport's bound, within which pings keep a live peer open.
 */
class TransportIdleTimeoutTest {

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

    @Test
    void aTimeoutTheApplicationSetsReachesTheTransport() {
        FoySession session = TestSessions.open(new Recorder(s -> { }), peer);

        session.setMaxIdleTimeout(600_000);

        assertEquals(Duration.ofSeconds(1210), peer.idleTimeout(), "not bounded by the transport's 60 seconds");
    }

    @Test
    void theTransportsBoundOfTheLongestTimeoutDoesNotOverflow() {
        assertEquals(Duration.ofMillis(Long.MAX_VALUE).multipliedBy(2).plusSeconds(10),
                FoySession.transportIdleTimeout(Long.MAX_VALUE));
    }

    @Test
    void noTimeoutLiftsTheTransportsBound() {
        FoySession session = TestSessions.open(new Recorder(s -> { }), peer);

        session.setMaxIdleTimeout(0);
        assertEquals(Duration.ZERO, peer.idleTimeout());

        session.setMaxIdleTimeout(30_000);
        assertEquals(Duration.ofSeconds(70), peer.idleTimeout());

        session.setMaxIdleTimeout(-5);
        assertEquals(Duration.ZERO, peer.idleTimeout(), "a negative timeout is none too");
    }

    @Test
    void aTimeoutSetBeforeTheOpenReachesTheTransportAtTheOpen() {
        FoySession session = TestSessions.session(new Recorder(s -> { }));
        session.setMaxIdleTimeout(300_000);
        assertNull(peer.idleTimeout(), "no transport before the open");

        session.onOpen(peer);

        assertEquals(Duration.ofSeconds(610), peer.idleTimeout());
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
