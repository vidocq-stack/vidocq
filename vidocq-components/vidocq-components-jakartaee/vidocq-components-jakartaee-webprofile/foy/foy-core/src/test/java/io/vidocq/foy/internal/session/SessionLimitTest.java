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
package io.vidocq.foy.internal.session;

import io.vidocq.foy.internal.container.VidocqServletContext;
import io.vidocq.foy.internal.listener.ListenerRegistry;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BUG-20261206-110: the live sessions of an application are bounded. At the limit, a new session takes the place of
 * the oldest idle session that holds no login and either holds no attribute or was never joined by its client; when
 * there is none, the creation is refused with {@link TooManySessionsException}.
 */
class SessionLimitTest {

    private InMemorySessionStore store;
    private final List<String> destroyed = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        store = new InMemorySessionStore();
        destroyed.clear();
    }

    private SessionManager manager(int maxActiveSessions) {
        var manager = new SessionManager(store, new VidocqServletContext("/"), 1800, maxActiveSessions);
        var registry = new ListenerRegistry();
        registry.register(new HttpSessionListener() {
            @Override public void sessionDestroyed(HttpSessionEvent se) { destroyed.add(se.getSession().getId()); }
        });
        manager.setListenerRegistry(registry);
        return manager;
    }

    /** The client sends the session's id back: it joins the session, then its request ends. */
    private static void join(SessionManager manager, HttpSessionImpl session) {
        var found = manager.find(session.getId());
        assertSame(session, found);
        found.endAccess();
    }

    @Test
    void atTheLimitTheOldestSessionNoClientJoinedMakesRoom() {
        var manager = manager(3);
        var first = manager.createNew();
        var second = manager.createNew();
        var third = manager.createNew();

        var fourth = manager.createNew();

        assertTrue(first.isInvalidated(), "the oldest never-joined session is evicted");
        assertEquals(List.of(first.getId()), destroyed, "its sessionDestroyed listeners run, as on an expiry");
        assertFalse(second.isInvalidated());
        assertFalse(third.isInvalidated());
        assertFalse(fourth.isInvalidated());
        assertEquals(3, store.size());
    }

    @Test
    void aNeverJoinedSessionIsEvictedEvenWithAttributes() {
        var manager = manager(1);
        var anonymous = manager.createNew();
        anonymous.setAttribute("csrf", "token");

        manager.createNew();

        assertTrue(anonymous.isInvalidated(), "no client ever came back to it");
    }

    @Test
    void aJoinedSessionThatHoldsNothingIsEvicted() {
        var manager = manager(1);
        var empty = manager.createNew();
        join(manager, empty);

        manager.createNew();

        assertTrue(empty.isInvalidated());
    }

    @Test
    void aJoinedSessionWithAttributesIsKeptAndTheCreationRefused() {
        var manager = manager(2);
        var cart = manager.createNew();
        join(manager, cart);
        cart.setAttribute("cart", "1");
        var other = manager.createNew();
        join(manager, other);
        other.setAttribute("cart", "2");

        var refused = assertThrows(TooManySessionsException.class, manager::createNew);

        assertEquals(2, refused.limit());
        assertInstanceOf(IllegalStateException.class, refused, "getSession(true) throws what the spec allows");
        assertFalse(cart.isInvalidated());
        assertFalse(other.isInvalidated());
        assertEquals(List.of(), destroyed);
        assertEquals(2, store.size());
    }

    @Test
    void aSessionHoldingALoginIsNeverEvicted() {
        var manager = manager(1);
        var loggedIn = manager.createNew();
        loggedIn.setNote(HttpSessionImpl.LOGIN_NOTE, "alice");

        assertThrows(TooManySessionsException.class, manager::createNew);
        assertFalse(loggedIn.isInvalidated(), "even never joined: the redirect after a login comes next");
    }

    @Test
    void aSessionInUseByARequestIsNeverEvicted() {
        var manager = manager(2);
        var first = manager.createForRequest();
        var second = manager.createForRequest();

        assertThrows(TooManySessionsException.class, manager::createNew);
        assertFalse(first.isInvalidated());
        assertFalse(second.isInvalidated());

        // Once its request ends, it is idle and makes room.
        first.endAccess();
        var third = manager.createNew();
        assertTrue(first.isInvalidated());
        assertFalse(third.isInvalidated());
    }

    @Test
    void anInvalidationFreesItsPlace() {
        var manager = manager(1);
        var first = manager.createNew();
        first.setAttribute("kept", "yes");
        join(manager, first);
        assertThrows(TooManySessionsException.class, manager::createNew);

        first.invalidate();

        assertDoesNotThrow(manager::createNew);
        assertEquals(1, store.size());
    }

    @Test
    void anIdChangeKeepsTheCount() {
        var manager = manager(2);
        var first = manager.createNew();
        join(manager, first);
        first.setAttribute("kept", "yes");
        manager.changeSessionId(first);
        var second = manager.createNew();
        join(manager, second);
        second.setAttribute("kept", "yes");

        assertThrows(TooManySessionsException.class, manager::createNew, "the re-keyed session counts once");
        assertEquals(2, store.size());
    }

    @Test
    void minusOneLiftsTheLimit() {
        var manager = manager(-1);
        List<HttpSessionImpl> sessions = new ArrayList<>();
        for (int i = 0; i < 50; i++) sessions.add(manager.createNew());

        assertEquals(50, store.size());
        assertTrue(sessions.stream().noneMatch(HttpSessionImpl::isInvalidated));
        assertEquals(0, manager.evictionCandidates(), "nothing is tracked without a limit");
    }

    @Test
    void theDefaultLimitIsTheDocumentedOne() {
        var manager = new SessionManager(store, new VidocqServletContext("/"), 1800);
        assertEquals(10_000, manager.maxActiveSessions());
    }

    @Test
    void aFloodOfNeverJoinedSessionsNeverTouchesTheSessionsInUse() {
        var manager = manager(10);
        var loggedIn = manager.createNew();
        join(manager, loggedIn);
        loggedIn.setNote(HttpSessionImpl.LOGIN_NOTE, "alice");
        var cart = manager.createNew();
        join(manager, cart);
        cart.setAttribute("cart", "1");

        for (int i = 0; i < 1_000; i++) manager.createNew();

        assertFalse(loggedIn.isInvalidated());
        assertFalse(cart.isInvalidated());
        assertEquals(10, store.size());
        assertTrue(manager.evictionCandidates() <= 10, "the candidates are bounded by the live sessions");
    }

    @Test
    void importedSessionsCountAndMakeRoomOnlyWhenEmpty() {
        var old = new SessionManager(new InMemorySessionStore(), new VidocqServletContext("/"), 1800, -1);
        old.createNew().setAttribute("cart", "1");
        old.createNew().setAttribute("cart", "2");
        old.createNew();
        byte[] export = old.closeExporting();

        var manager = manager(3);
        assertEquals(3, manager.importSessions(export, getClass().getClassLoader()).imported());
        assertEquals(3, store.size());

        var created = manager.createNew();
        assertEquals(3, store.size(), "the empty imported session made room");
        assertEquals(1, destroyed.size());
        join(manager, created);
        created.setAttribute("cart", "3");
        assertThrows(TooManySessionsException.class, manager::createNew,
                "imported sessions are no longer new: with attributes, they stay");
    }

    @Test
    void concurrentCreationsAtTheLimitNeverGoBeyondIt() throws Exception {
        var manager = manager(50);
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<?>> tasks = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                tasks.add(executor.submit(() -> {
                    for (int i = 0; i < 500; i++) manager.createNew();
                }));
            }
            for (var task : tasks) task.get();
        }
        assertEquals(50, store.size());
        assertEquals(4_000 - 50, destroyed.size(), "every other session made room, with its listeners");
    }

    @Test
    void theReaperForgetsTheSessionsThatCanNoLongerBeEvicted() {
        var manager = manager(10);
        for (int i = 0; i < 5; i++) {
            var kept = manager.createNew();
            join(manager, kept);
            kept.setAttribute("kept", "yes");
        }
        for (int i = 0; i < 3; i++) manager.createNew().invalidate();
        manager.createNew();
        assertEquals(9, manager.evictionCandidates());

        manager.reap();

        assertEquals(1, manager.evictionCandidates(), "only the session that holds nothing is left");
    }
}
