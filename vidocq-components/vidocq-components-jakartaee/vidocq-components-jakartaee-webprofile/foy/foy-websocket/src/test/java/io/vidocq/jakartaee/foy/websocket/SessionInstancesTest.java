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

import jakarta.websocket.CloseReason.CloseCodes;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When the instances of a connection are destroyed: once, after its last callback. */
class SessionInstancesTest {

    private static final int NORMAL = CloseCodes.NORMAL_CLOSURE.getCode();
    private static final int CUT = CloseCodes.CLOSED_ABNORMALLY.getCode();
    private static final String DESTROYED = "destroyed";

    private final FakePeer peer = new FakePeer();
    private final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    private final FoySession session = TestSessions.session(new TestSessions.Recorder(), () -> events.add(DESTROYED));
    private final FoyUpgradeHandler handler = handler(session);

    private static FoyUpgradeHandler handler(FoySession session) {
        var handler = new FoyUpgradeHandler();
        handler.prepare(session);
        return handler;
    }

    @Test
    void theyEndWithTheConnection() {
        session.onOpen(peer);
        assertEquals(List.of(), List.copyOf(events));

        session.onClose(NORMAL, "");
        handler.destroy();

        assertEquals(List.of(DESTROYED), List.copyOf(events));
    }

    @Test
    void theyEndWithAConnectionThatNeverOpened() {
        handler.destroy();
        handler.destroy();

        assertEquals(List.of(DESTROYED), List.copyOf(events));
    }

    @Test
    void theyOutliveTheSendInProgress() throws Exception {
        session.onOpen(peer);
        peer.blockWrites();
        session.getAsyncRemote().sendText("held", result -> events.add("sent " + result.isOK()));
        assertTrue(peer.writing.await(10, SECONDS));

        session.onClose(CUT, "");
        handler.destroy();
        assertEquals(List.of(), List.copyOf(events), "the handler of the send in progress was not called yet");
        peer.vanish();

        assertEquals("sent false", events.poll(10, SECONDS));
        assertEquals(DESTROYED, events.poll(10, SECONDS));
    }
}
