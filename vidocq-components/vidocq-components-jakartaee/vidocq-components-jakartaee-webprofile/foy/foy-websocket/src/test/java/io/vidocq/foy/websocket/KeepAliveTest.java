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

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.foy.websocket.TestSessions.Recorder;
import jakarta.websocket.CloseReason.CloseCodes;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.PongMessage;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

/**
 * BUG-20261210-11: the container's default idle timeout closes a silent peer, and pings keep a live one open; a
 * timeout the application sets is the plain one of the API.
 */
class KeepAliveTest {

    /** Short enough to keep the test quick, long enough for a loaded machine to answer each ping. */
    private static final long TIMEOUT = 300;
    private static final long WAIT = 10;
    private static final String IDLE_TIMEOUT = "idle timeout";
    private static final String KEEP_ALIVE_PING = "ping:io.vidocq.foy.keep-alive";
    private static final ByteBuffer KEEP_ALIVE_PONG =
            ByteBuffer.wrap("io.vidocq.foy.keep-alive".getBytes(StandardCharsets.US_ASCII));

    private final FakePeer peer = new FakePeer();

    private static FoyServerContainer keepAliveContainer() {
        return new FoyServerContainer(OriginPolicy.parse(null), null, TIMEOUT);
    }

    @Test
    void aSilentPeerIsPingedThenClosedByTheDefaultIdleTimeout() throws Exception {
        var endpoint = new Recorder();
        FoySession session = TestSessions.session(keepAliveContainer(), endpoint);
        session.onOpen(peer);

        assertEquals(KEEP_ALIVE_PING, peer.sentControls.poll(WAIT, SECONDS));
        assertTrue(peer.closed.await(WAIT, SECONDS), "the silent peer was never closed");
        session.onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), "");

        assertEquals(CloseCodes.GOING_AWAY.getCode(), peer.closeCode());
        TestSessions.assertClosedByTheContainer(endpoint, IDLE_TIMEOUT);
        assertEquals(List.of(KEEP_ALIVE_PING), peer.controls);
    }

    @Test
    void aPeerThatAnswersThePingsStaysOpenAndThePongsReachNoHandler() throws Exception {
        List<PongMessage> pongs = new CopyOnWriteArrayList<>();
        var endpoint = new Recorder(session ->
                session.addMessageHandler(PongMessage.class, (MessageHandler.Whole<PongMessage>) pongs::add));
        FoySession session = TestSessions.session(keepAliveContainer(), endpoint);
        session.onOpen(peer);

        // Four rounds take at least twice the timeout: only the answers kept the session open.
        for (int round = 0; round < 4; round++) {
            assertEquals(KEEP_ALIVE_PING, peer.sentControls.poll(WAIT, SECONDS), "round " + round);
            session.onPong(KEEP_ALIVE_PONG.duplicate());
        }

        assertTrue(session.isOpen());
        assertEquals(List.of(), endpoint.closes);
        assertEquals(List.of(), pongs);
        assertEquals(TIMEOUT, session.getMaxIdleTimeout());

        session.onPong(ByteBuffer.wrap(new byte[] {1, 2, 3}));
        assertEquals(1, pongs.size(), "an application pong reaches its handler");

        assertTrue(peer.closed.await(WAIT, SECONDS), "the peer that stopped answering was never closed");
        session.onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), "");
        TestSessions.assertClosedByTheContainer(endpoint, IDLE_TIMEOUT);
    }

    @Test
    void aMessageOfThePeerAnswersThePingToo() throws Exception {
        var endpoint = new Recorder();
        FoySession session = TestSessions.session(keepAliveContainer(), endpoint);
        session.onOpen(peer);

        for (int round = 0; round < 4; round++) {
            assertEquals(KEEP_ALIVE_PING, peer.sentControls.poll(WAIT, SECONDS), "round " + round);
            session.onText("still here");
        }

        assertTrue(session.isOpen());
        assertEquals(List.of(), endpoint.closes);
        session.close();
    }

    @Test
    void anIdleTimeoutTheApplicationSetsSendsNoPing() throws Exception {
        var endpoint = new Recorder(session -> session.setMaxIdleTimeout(TIMEOUT));
        FoySession session = TestSessions.session(
                new FoyServerContainer(OriginPolicy.parse(null), null), endpoint);
        session.onOpen(peer);

        assertTrue(peer.closed.await(WAIT, SECONDS));
        session.onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), "");

        TestSessions.assertClosedByTheContainer(endpoint, IDLE_TIMEOUT);
        assertEquals(List.of(), peer.controls);
    }

    @Test
    void aDefaultIdleTimeoutTheApplicationSetsSendsNoPing() throws Exception {
        var container = keepAliveContainer();
        container.setDefaultMaxSessionIdleTimeout(TIMEOUT);
        var endpoint = new Recorder();
        FoySession session = TestSessions.session(container, endpoint);
        session.onOpen(peer);

        assertTrue(peer.closed.await(WAIT, SECONDS));
        session.onClose(CloseCodes.CLOSED_ABNORMALLY.getCode(), "");

        TestSessions.assertClosedByTheContainer(endpoint, IDLE_TIMEOUT);
        assertEquals(List.of(), peer.controls);
    }

    @Test
    void theDefaultIdleTimeoutIsTwoMinutesAndTheInitParameterSetsIt() {
        var container = new FoyServerContainer(OriginPolicy.parse(null), null);
        assertEquals(120_000, container.getDefaultMaxSessionIdleTimeout());
        assertTrue(container.keepsAlive());

        assertEquals(120_000, FoyServerContainer.keepAliveIdleTimeout(null));
        assertEquals(120_000, FoyServerContainer.keepAliveIdleTimeout(" "));
        assertEquals(5_000, FoyServerContainer.keepAliveIdleTimeout(" 5000 "));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> FoyServerContainer.keepAliveIdleTimeout("2m"));
        assertTrue(failure.getMessage().contains(FoyServerContainer.IDLE_TIMEOUT_PARAMETER), failure.getMessage());
    }

    @Test
    void zeroOrLessLeavesTheSessionsWithoutIdleTimeout() {
        var container = new FoyServerContainer(OriginPolicy.parse(null), null, -1);

        assertEquals(0, container.getDefaultMaxSessionIdleTimeout());
        assertFalse(container.keepsAlive());
        assertEquals(0, TestSessions.session(container, new Recorder()).getMaxIdleTimeout());
    }
}
