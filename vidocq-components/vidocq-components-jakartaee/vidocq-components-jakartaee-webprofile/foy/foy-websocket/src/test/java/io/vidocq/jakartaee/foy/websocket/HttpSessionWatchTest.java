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

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.websocket.CloseReason.CloseCodes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The end of the HTTP session that holds the login of a WebSocket session, at the edges the end-to-end tests cannot
 * reach in order: an end whose {@code sessionDestroyed} runs, the HTTP session still valid, before the WebSocket
 * session's watch registers (BUG-20261212-10), and a logout that keeps the HTTP session and runs between the
 * handshake and the open of the WebSocket session (BUG-20261219-49).
 */
@Timeout(30)
class HttpSessionWatchTest {

    @Test
    void anEndStillRunningWhenTheWatchRegistersClosesTheSession() throws Exception {
        var container = new FoyServerContainer(OriginPolicy.parse(null), null);
        var valid = new AtomicBoolean(true);
        HttpSession httpSession = TestSessions.httpSession("s1", valid);
        var endpoint = new TestSessions.Recorder();
        FoySession session = TestSessions.authenticated(container, endpoint, "alice", httpSession);
        var peer = new FakePeer();

        // sessionDestroyed runs while the HTTP session is still valid, and before the watch exists.
        new HttpSessionWatch(container).sessionDestroyed(new HttpSessionEvent(httpSession));
        session.onOpen(peer);

        assertTrue(peer.closed.await(10, SECONDS), "no Close went out");
        assertEquals(CloseCodes.VIOLATED_POLICY.getCode(), peer.closeCode());
        assertEquals("the HTTP session ended", peer.closeReason());
        assertNull(session.getUserPrincipal());
    }

    @Test
    void anEndOnceTheSessionReadsInvalidIsForgottenAndOtherSessionsStayOpen() {
        var container = new FoyServerContainer(OriginPolicy.parse(null), null);
        var ended = new AtomicBoolean(true);
        HttpSession first = TestSessions.httpSession("s1", ended);
        container.httpSessionEnded(first);
        ended.set(false); // the invalidation completed

        HttpSession other = TestSessions.httpSession("s2", new AtomicBoolean(true));
        FoySession session = TestSessions.authenticated(container, new TestSessions.Recorder(), "bob", other);
        var peer = new FakePeer();
        session.onOpen(peer);

        assertTrue(session.isOpen(), "another HTTP session's end does not close this one");
        assertEquals("bob", session.getUserPrincipal().getName());
    }

    @Test
    void aLogoutBetweenTheHandshakeAndTheOpenClosesTheSession() throws Exception {
        var container = new FoyServerContainer(OriginPolicy.parse(null), null);
        HttpSession httpSession = TestSessions.httpSession("s1", new AtomicBoolean(true));
        FoySession session = TestSessions.authenticated(container, new TestSessions.Recorder(), "alice", httpSession);
        var peer = new FakePeer();

        // The logout runs once the handshake read the principal, and before the watch exists.
        new HttpSessionWatch(container).loggedOut(httpSession);
        session.onOpen(peer);

        assertLoggedOut(session, peer);
    }

    @Test
    void aLogoutThenAnIdChangeBeforeTheOpenStillClosesTheSession() throws Exception {
        var container = new FoyServerContainer(OriginPolicy.parse(null), null);
        var id = new AtomicReference<>("s1");
        HttpSession httpSession = httpSessionNamed(id);
        FoySession session = TestSessions.authenticated(container, new TestSessions.Recorder(), "alice", httpSession);
        var peer = new FakePeer();
        var watch = new HttpSessionWatch(container);

        watch.loggedOut(httpSession);
        id.set("s2"); // a new login rotates the id
        watch.sessionIdChanged(new HttpSessionEvent(httpSession), "s1");
        session.onOpen(peer);

        assertLoggedOut(session, peer);
    }

    @Test
    void aLogoutBeforeTheHandshakeOrOfAnotherHttpSessionLeavesTheSessionOpen() {
        var container = new FoyServerContainer(OriginPolicy.parse(null), null);
        HttpSession httpSession = TestSessions.httpSession("s1", new AtomicBoolean(true));
        HttpSession other = TestSessions.httpSession("s2", new AtomicBoolean(true));
        var watch = new HttpSessionWatch(container);

        // A logout, then a login again on the same HTTP session, before the handshake.
        watch.loggedOut(httpSession);
        FoySession session = TestSessions.authenticated(container, new TestSessions.Recorder(), "bob", httpSession);
        watch.loggedOut(other);
        session.onOpen(new FakePeer());

        assertTrue(session.isOpen(), "a logout the handshake came after does not close the session");
        assertEquals("bob", session.getUserPrincipal().getName());
    }

    private static void assertLoggedOut(FoySession session, FakePeer peer) throws InterruptedException {
        assertTrue(peer.closed.await(10, SECONDS), "no Close went out");
        assertEquals(CloseCodes.VIOLATED_POLICY.getCode(), peer.closeCode());
        assertEquals("the user logged out", peer.closeReason());
        assertNull(session.getUserPrincipal());
    }

    /** A valid HTTP session whose id is what {@code id} holds. */
    private static HttpSession httpSessionNamed(AtomicReference<String> id) {
        return (HttpSession) Proxy.newProxyInstance(HttpSessionWatchTest.class.getClassLoader(),
                new Class<?>[] {HttpSession.class}, (proxy, m, args) -> switch (m.getName()) {
                    case "getId" -> id.get();
                    case "getCreationTime" -> 0L;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }
}
