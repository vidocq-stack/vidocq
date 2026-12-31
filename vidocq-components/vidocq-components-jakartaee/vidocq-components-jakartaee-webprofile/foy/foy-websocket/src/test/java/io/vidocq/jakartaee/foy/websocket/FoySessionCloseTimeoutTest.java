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

import io.vidocq.jakartaee.foy.websocket.TestSessions.Recorder;
import jakarta.websocket.CloseReason;
import jakarta.websocket.CloseReason.CloseCodes;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A close of the session whose Close frame waits, behind a send to a peer that reads at a trickle, past the close
 * timeout cuts the connection (BUG-20261212-18): the idle timeout, the send timeout and {@code Session.close()} end
 * the session within a bound, and the endpoint hears the reason of the close that cut it. An orderly close never
 * waits that long and cuts nothing.
 */
class FoySessionCloseTimeoutTest {

    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final Duration CLOSE_TIMEOUT = Duration.ofMillis(100);

    private final FakePeer peer = new FakePeer();
    private final Recorder endpoint = new Recorder();
    private final FoySession session = TestSessions.open(endpoint, peer);

    /**
     * The idle timeout closes a session whose Close a send to a slow reader holds: past the close timeout the
     * connection is cut, so the timer's thread is free again, and the endpoint hears the idle timeout once the
     * transport reports the cut.
     */
    @Test
    void theIdleTimeoutCutsAPeerThatHoldsItsClose() throws Exception {
        session.closeTimeout(CLOSE_TIMEOUT);
        peer.holdCloseFrames();

        session.setMaxIdleTimeout(50);

        assertTrue(peer.aborted.await(WAIT.toSeconds(), SECONDS), "the held close must cut the connection");
        session.onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), "");

        assertEquals(-1, peer.closeCode(), "no Close frame went out");
        TestSessions.assertClosedByTheContainer(endpoint, "idle timeout");
        assertFalse(session.isOpen(), "the session is closed");
    }

    /**
     * {@code Session.close()} on a peer that holds its Close returns once the close timeout cut the connection,
     * and the endpoint hears the application's own reason: this side closed first.
     */
    @Test
    void anApplicationCloseReturnsOnceItsTimeoutCutTheConnection() throws Exception {
        session.closeTimeout(CLOSE_TIMEOUT);
        peer.holdCloseFrames();

        Thread closing = Thread.ofVirtual().start(() -> {
            try {
                session.close(new CloseReason(CloseCodes.getCloseCode(4000), "bye"));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });

        assertTrue(closing.join(WAIT), "Session.close() must return within its timeout");
        assertTrue(peer.aborted.await(0, MILLISECONDS), "the connection was cut");
        session.onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), "");

        assertEquals(1, endpoint.closes.size(), endpoint.closes::toString);
        assertEquals(4000, endpoint.closes.getFirst().getCloseCode().getCode());
        assertEquals("bye", endpoint.closes.getFirst().getReasonPhrase());
    }

    /** A Close that goes out within the timeout cuts nothing: the closing handshake goes on as before. */
    @Test
    void anOrderlyCloseCutsNothing() throws Exception {
        session.closeTimeout(CLOSE_TIMEOUT);

        session.close();

        assertEquals(CloseCodes.NORMAL_CLOSURE.getCode(), peer.closeCode(), "the Close went out");
        assertFalse(peer.aborted.await(CLOSE_TIMEOUT.multipliedBy(3).toMillis(), MILLISECONDS),
                "an orderly close must not cut the connection");
        session.onClose(CloseCodes.NORMAL_CLOSURE.getCode(), "");
        assertEquals(1, endpoint.closes.size(), endpoint.closes::toString);
        assertEquals(CloseCodes.NORMAL_CLOSURE, endpoint.closes.getFirst().getCloseCode());
    }

    /** The default close timeout is bounded. */
    @Test
    void theDefaultCloseTimeoutIsBounded() {
        assertTrue(FoySession.CLOSE_TIMEOUT.isPositive(), "a close must be bounded by default");
    }
}
