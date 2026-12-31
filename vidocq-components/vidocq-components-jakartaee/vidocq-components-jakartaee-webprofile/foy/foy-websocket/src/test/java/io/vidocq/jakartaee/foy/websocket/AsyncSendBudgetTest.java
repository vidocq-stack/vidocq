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

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.foy.websocket.TestSessions.Recorder;
import jakarta.websocket.CloseReason.CloseCodes;
import jakarta.websocket.RemoteEndpoint;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * BUG-20261219-48: the bytes that wait in the asynchronous send queues of all the sessions of a container are bounded
 * together. A send beyond that bound closes the session that holds the most: another one when it holds more than the
 * sender, the sender otherwise.
 */
class AsyncSendBudgetTest {

    private static final long WAIT = 10;
    private static final String QUEUE_FULL = "send queue full";
    private static final long PER_SESSION = 1 << 20;

    private final List<FakePeer> peers = new ArrayList<>();
    private final List<FoySession> sessions = new ArrayList<>();

    @AfterEach
    void closeTheSessions() {
        for (FakePeer peer : peers) {
            peer.releaseClose();
            peer.releaseWrites();
        }
        for (FoySession session : sessions) {
            session.onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), "");
        }
    }

    private static FoyServerContainer container(long maxTotalQueuedBytes) {
        return new FoyServerContainer(OriginPolicy.parse(null), null,
                new SessionLimits(0, 100, PER_SESSION, maxTotalQueuedBytes));
    }

    /** A session of {@code container} whose first send is being written and held: what follows waits. */
    private RemoteEndpoint.Async holding(FoyServerContainer container) throws InterruptedException {
        var peer = new FakePeer();
        FoySession session = TestSessions.session(container, new Recorder());
        session.onOpen(peer);
        peers.add(peer);
        sessions.add(session);
        RemoteEndpoint.Async async = session.getAsyncRemote();
        peer.blockWrites();
        assertFalse(async.sendText("being written").isDone(), "the first send is held");
        assertTrue(peer.writing.await(WAIT, SECONDS), "the first send was never written");
        return async;
    }

    private static Throwable failure(Future<Void> send) {
        return assertThrows(ExecutionException.class, () -> send.get(WAIT, SECONDS)).getCause();
    }

    @Test
    void aSendBeyondTheContainerBudgetClosesTheSessionThatHoldsTheMost() throws Exception {
        FoyServerContainer container = container(20);
        RemoteEndpoint.Async heavy = holding(container);
        Future<Void> heavyQueued = heavy.sendText("x".repeat(15));
        RemoteEndpoint.Async light = holding(container);
        Future<Void> lightFirst = light.sendText("abc");

        Future<Void> lightSecond = light.sendText("defg");

        assertInstanceOf(IOException.class, failure(heavyQueued));
        assertTrue(peers.get(0).closed.await(WAIT, SECONDS), "the heaviest session was not closed");
        assertEquals(QUEUE_FULL, peers.get(0).closeReason());
        assertFalse(lightFirst.isDone(), "a send of the lighter session failed");
        assertFalse(lightSecond.isDone(), "the send that went beyond the budget failed");
        peers.get(1).releaseWrites();
        assertNull(lightFirst.get(WAIT, SECONDS));
        assertNull(lightSecond.get(WAIT, SECONDS));
        assertEquals(1, peers.get(1).closed.getCount(), "the lighter session was closed");
    }

    @Test
    void aSendBeyondTheContainerBudgetClosesItsOwnSessionWhenItHoldsTheMost() throws Exception {
        FoyServerContainer container = container(20);
        RemoteEndpoint.Async light = holding(container);
        Future<Void> lightQueued = light.sendText("x".repeat(10));
        RemoteEndpoint.Async heavy = holding(container);
        Future<Void> heavyFirst = heavy.sendText("y".repeat(12));

        Future<Void> beyond = heavy.sendText("z");

        Throwable refused = failure(beyond);
        assertInstanceOf(IOException.class, refused);
        assertTrue(refused.getMessage().contains("send queue"), refused.getMessage());
        assertInstanceOf(IOException.class, failure(heavyFirst));
        assertTrue(peers.get(1).closed.await(WAIT, SECONDS), "the sender was not closed");
        assertEquals(QUEUE_FULL, peers.get(1).closeReason());
        assertFalse(lightQueued.isDone(), "a send of the lighter session failed");
        peers.get(0).releaseWrites();
        assertNull(lightQueued.get(WAIT, SECONDS));
    }

    @Test
    void aLoneSessionBeyondTheContainerBudgetCloses() throws Exception {
        RemoteEndpoint.Async alone = holding(container(5));
        Future<Void> first = alone.sendText("abc");

        Future<Void> beyond = alone.sendText("def");

        assertInstanceOf(IOException.class, failure(beyond));
        assertInstanceOf(IOException.class, failure(first));
        assertTrue(peers.get(0).closed.await(WAIT, SECONDS), "the session was not closed");
        assertEquals(QUEUE_FULL, peers.get(0).closeReason());
    }

    @Test
    void writtenSendsGiveTheirBytesBack() throws Exception {
        FoyServerContainer container = container(20);
        RemoteEndpoint.Async first = holding(container);
        RemoteEndpoint.Async second = holding(container);
        peers.forEach(FakePeer::releaseWrites);

        for (int i = 0; i < 50; i++) {
            assertNull(first.sendText("12345678").get(WAIT, SECONDS), "send " + i);
            assertNull(second.sendText("12345678").get(WAIT, SECONDS), "send " + i);
        }

        for (FakePeer peer : peers) {
            assertEquals(1, peer.closed.getCount(), "a session was closed");
        }
    }

    @Test
    void noContainerBudgetLeavesOnlyTheBoundOfEachSession() throws Exception {
        FoyServerContainer container = container(0);
        List<Future<Void>> queued = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            RemoteEndpoint.Async async = holding(container);
            queued.add(async.sendText("x".repeat(1_000)));
            queued.add(async.sendText("y".repeat(1_000)));
        }

        for (Future<Void> send : queued) {
            assertFalse(send.isDone(), "a send failed without a container budget");
        }
    }

    @Test
    void theContextParameterSetsTheContainerBudget() {
        assertEquals(256L << 20, SessionLimits.DEFAULTS.maxTotalQueuedBytes());
        assertEquals(1_000, SessionLimits.of(
                name -> SessionLimits.MAX_TOTAL_QUEUED_BYTES_PARAMETER.equals(name) ? " 1000 " : null)
                .maxTotalQueuedBytes());
        assertEquals(SessionLimits.DEFAULTS.maxTotalQueuedBytes(),
                new SessionLimits(0, 1, 1).maxTotalQueuedBytes());
        var failure = assertThrows(IllegalArgumentException.class, () -> SessionLimits.of(
                name -> SessionLimits.MAX_TOTAL_QUEUED_BYTES_PARAMETER.equals(name) ? "1G" : null));
        assertTrue(failure.getMessage().contains(SessionLimits.MAX_TOTAL_QUEUED_BYTES_PARAMETER), failure.getMessage());
    }
}
