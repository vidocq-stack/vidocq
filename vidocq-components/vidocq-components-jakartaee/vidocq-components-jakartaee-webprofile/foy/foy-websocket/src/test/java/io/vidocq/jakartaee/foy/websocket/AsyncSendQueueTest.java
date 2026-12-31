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
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * BUG-20261210-12: the asynchronous sends waiting behind the one being written are bounded in number and in size; a
 * send beyond the bound fails and closes the session, and a send timeout fails what waits at once.
 */
class AsyncSendQueueTest {

    private static final long WAIT = 10;
    private static final String QUEUE_FULL = "send queue full";

    private final FakePeer peer = new FakePeer();
    private final Recorder endpoint = new Recorder();
    private FoySession session;

    @AfterEach
    void closeTheSession() {
        peer.releaseClose();
        peer.releaseWrites();
        if (session != null) {
            session.onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), "");
        }
    }

    private RemoteEndpoint.Async open(int maxQueuedSends, long maxQueuedBytes) {
        var limits = new SessionLimits(0, maxQueuedSends, maxQueuedBytes);
        session = TestSessions.session(new FoyServerContainer(OriginPolicy.parse(null), null, limits), endpoint);
        session.onOpen(peer);
        return session.getAsyncRemote();
    }

    /** Holds the writes, and waits until the first send is being written: what follows waits in the queue. */
    private Future<Void> writing(RemoteEndpoint.Async async) throws InterruptedException {
        peer.blockWrites();
        Future<Void> first = async.sendText("being written");
        assertTrue(peer.writing.await(WAIT, SECONDS), "the first send was never written");
        return first;
    }

    private static Throwable failure(Future<Void> send) {
        return assertThrows(ExecutionException.class, () -> send.get(WAIT, SECONDS)).getCause();
    }

    @Test
    void aSendBeyondTheMostQueuedSendsFailsWhatWaitsAndClosesTheSession() throws Exception {
        RemoteEndpoint.Async async = open(3, 1 << 20);
        assertFalse(writing(async).isDone(), "the first send is held");
        List<Future<Void>> queued = List.of(async.sendText("1"), async.sendText("2"), async.sendText("3"));

        Future<Void> beyond = async.sendText("4");

        Throwable refused = failure(beyond);
        assertInstanceOf(IOException.class, refused);
        assertTrue(refused.getMessage().contains("send queue"), refused.getMessage());
        for (Future<Void> send : queued) {
            assertInstanceOf(IOException.class, failure(send));
        }
        assertInstanceOf(IOException.class, failure(async.sendText("after")));
        assertTrue(peer.closed.await(WAIT, SECONDS), "the session was not closed");
        assertEquals(CloseCodes.GOING_AWAY.getCode(), peer.closeCode());
        assertEquals(QUEUE_FULL, peer.closeReason());
        session.onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), "");
        TestSessions.assertClosedByTheContainer(endpoint, QUEUE_FULL);
    }

    @Test
    void aSendBeyondTheMostQueuedBytesFails() throws Exception {
        RemoteEndpoint.Async async = open(100, 10);
        assertFalse(writing(async).isDone(), "the first send is held");
        Future<Void> fits = async.sendBinary(ByteBuffer.allocate(8));

        Future<Void> beyond = async.sendObject("abc");

        assertInstanceOf(IOException.class, failure(beyond));
        assertInstanceOf(IOException.class, failure(fits));
        assertTrue(peer.closed.await(WAIT, SECONDS), "the session was not closed");
        assertEquals(QUEUE_FULL, peer.closeReason());
    }

    @Test
    void aSendLargerThanTheMostQueuedBytesIsWrittenWhenNothingWaits() throws Exception {
        RemoteEndpoint.Async async = open(100, 10);

        assertNull(async.sendObject(new byte[64]).get(WAIT, SECONDS));
        assertNull(async.sendText("x".repeat(64)).get(WAIT, SECONDS));
        assertNull(async.sendObject(42).get(WAIT, SECONDS));

        assertEquals(List.of(), endpoint.closes);
        assertEquals(3, peer.messages.size());
    }

    @Test
    void aWrittenSendFreesItsPlace() throws Exception {
        RemoteEndpoint.Async async = open(1, 10);

        for (int i = 0; i < 50; i++) {
            assertNull(async.sendText("12345678").get(WAIT, SECONDS), "send " + i);
        }

        assertEquals(50, peer.texts().size());
        assertEquals(List.of(), endpoint.closes);
    }

    /**
     * A send timeout fails the sends waiting behind the expired one at once, and every later send, even while the
     * close it starts waits for the write in progress (Chappe's write lock).
     */
    @Test
    void aSendTimeoutFailsWhatWaitsBeforeTheCloseGetsThrough() throws Exception {
        RemoteEndpoint.Async async = open(100, 1 << 20);
        async.setSendTimeout(200);
        peer.holdCloseFrames();
        Future<Void> stuck = writing(async);
        Future<Void> waiting = async.sendText("waiting");

        assertInstanceOf(SocketTimeoutException.class, failure(stuck));
        assertTrue(peer.closeHeld.await(WAIT, SECONDS), "the close did not start");

        // The close is held: what waited failed before it started, and a later send fails as it is queued.
        assertTrue(waiting.isDone(), "the waiting send still waits for the close");
        assertInstanceOf(IOException.class, failure(waiting));
        Future<Void> after = async.sendText("after");
        assertTrue(after.isDone(), "a send after the timeout was queued");
        assertInstanceOf(IOException.class, failure(after));
    }

    @Test
    void theContextParametersSetTheLimits() {
        UnaryOperator<String> parameters = name -> switch (name) {
            case SessionLimits.IDLE_TIMEOUT_PARAMETER -> "0";
            case SessionLimits.MAX_QUEUED_SENDS_PARAMETER -> " 20 ";
            case SessionLimits.MAX_QUEUED_BYTES_PARAMETER -> "-1";
            default -> null;
        };

        assertEquals(new SessionLimits(0, 20, -1), SessionLimits.of(parameters));
        assertEquals(SessionLimits.DEFAULTS, SessionLimits.of(name -> null));
        assertEquals(SessionLimits.DEFAULTS, new SessionLimits(120_000, 10_000, 16L << 20));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> SessionLimits.of(name -> SessionLimits.MAX_QUEUED_BYTES_PARAMETER.equals(name) ? "16M" : null));
        assertTrue(failure.getMessage().contains(SessionLimits.MAX_QUEUED_BYTES_PARAMETER), failure.getMessage());
    }
}
