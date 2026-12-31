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
package io.vidocq.jakartaee.foy.internal.session;

import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import io.vidocq.jakartaee.foy.internal.listener.ListenerRegistry;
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
 * the oldest idle session that holds no login and either holds no attribute or was never joined by its client; without
 * one, of the least recently used idle session that holds no login. When every session is in use or holds a login,
 * the creation is refused with {@link TooManySessionsException}.
 */
class SessionLimitTest {

    private InMemorySessionStore store;
    private final List<String> destroyed = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        store = new InMemorySessionStore();
        destroyed.clear();
    }

    /** While set, every {@code sessionCreated} listener throws. */
    private volatile boolean failCreation;

    private SessionManager manager(int maxActiveSessions) {
        var manager = new SessionManager(store, new VidocqServletContext("/"), 1800, maxActiveSessions);
        var registry = new ListenerRegistry();
        registry.register(new HttpSessionListener() {
            @Override public void sessionCreated(HttpSessionEvent se) {
                if (failCreation) throw new IllegalStateException("sessionCreated failed");
            }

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
    void withoutASessionThatHoldsNothingTheLeastRecentlyUsedOneWithoutALoginMakesRoom() {
        var manager = manager(2);
        var cart = manager.createNew();
        join(manager, cart);
        cart.setAttribute("cart", "1");
        var other = manager.createNew();
        join(manager, other);
        other.setAttribute("cart", "2");
        join(manager, cart);

        var created = manager.createNew();

        assertTrue(other.isInvalidated(), "the least recently used, its attributes with it");
        assertFalse(cart.isInvalidated(), "used since: kept");
        assertEquals(List.of(other.getId()), destroyed, "its sessionDestroyed listeners run, as on an expiry");
        assertFalse(created.isInvalidated());
        assertEquals(2, store.size());
    }

    /** BUG-20261219-53: an anonymous session in use makes room; one an authenticated request uses does not. */
    @Test
    void whenEverySessionHoldsALoginOrIsInUseByAnAuthenticatedRequestTheCreationIsRefused() {
        var manager = manager(2);
        var loggedIn = manager.createNew();
        join(manager, loggedIn);
        loggedIn.setNote(HttpSessionImpl.LOGIN_NOTE, "alice");
        var inUse = manager.createForAuthenticatedRequest();
        inUse.setAttribute("cart", "1");

        var refused = assertThrows(TooManySessionsException.class, manager::createNew);

        assertEquals(2, refused.limit());
        assertInstanceOf(IllegalStateException.class, refused, "getSession(true) throws what the spec allows");
        assertFalse(loggedIn.isInvalidated());
        assertFalse(inUse.isInvalidated());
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
    void aSessionWhoseRequestEndedAuthenticatedIsKeptUntilTheLogout() {
        var manager = manager(1);
        var session = manager.createForRequest();
        session.setAttribute("caller", "alice");
        session.markAuthenticated();
        session.endAccess();

        assertThrows(TooManySessionsException.class, manager::createNew);
        assertFalse(session.isInvalidated());

        session.forgetLogin();
        manager.createNew();
        assertTrue(session.isInvalidated(), "logged out, it makes room like any anonymous session");
    }

    /**
     * Two requests per session, as a Jakarta Security FORM mechanism saving the page an anonymous caller asked for,
     * or a session-scoped bean: every session is joined and holds an attribute. New clients are still served.
     */
    @Test
    void twoRequestsPerSessionDoNotLockNewClientsOut() {
        var manager = manager(50);
        List<HttpSessionImpl> sessions = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            var s = manager.createForRequest();
            s.setAttribute("REQUESTED", "/secure/" + i);
            s.endAccess();
            join(manager, s);
            sessions.add(s);
        }

        var created = assertDoesNotThrow(manager::createForRequest);

        assertTrue(sessions.getFirst().isInvalidated(), "the least recently used made room");
        assertEquals(1, sessions.stream().filter(HttpSessionImpl::isInvalidated).count());
        assertFalse(created.isInvalidated());
        assertEquals(50, store.size());
    }

    /** Point of the review: the scan of the first choices goes past every candidate that can no longer make room. */
    @Test
    void theScanGoesPastAnyNumberOfSessionsThatCanNoLongerMakeRoom() {
        var manager = manager(101);
        var cart = manager.createNew();
        join(manager, cart);
        cart.setAttribute("cart", "1");
        for (int i = 0; i < 65; i++) manager.createNew().setNote(HttpSessionImpl.LOGIN_NOTE, "user" + i);
        List<HttpSessionImpl> anonymous = new ArrayList<>();
        for (int i = 0; i < 35; i++) anonymous.add(manager.createNew());

        manager.createNew();

        assertTrue(anonymous.getFirst().isInvalidated(), "the oldest session no client joined made room");
        assertFalse(cart.isInvalidated(), "the joined cart is only a second choice");
        assertEquals(101, store.size());
    }

    /** Point of the review: a {@code sessionCreated} listener that throws leaves no session counted. */
    @Test
    void aFailingSessionCreatedListenerLeavesNoSessionBehind() {
        var manager = manager(1);
        failCreation = true;

        assertThrows(IllegalStateException.class, manager::createForRequest);
        assertThrows(IllegalStateException.class, manager::createNew);

        assertEquals(0, store.size());
        assertEquals(2, destroyed.size(), "each one ended, with its sessionDestroyed listeners");
        failCreation = false;
        var created = assertDoesNotThrow(manager::createNew, "the limit kept no place for them");
        assertFalse(created.isInvalidated());
    }

    /** A manager of {@code limit} sessions whose store counts its scans in {@code scans}. */
    private SessionManager scanCounting(int limit, java.util.concurrent.atomic.AtomicInteger scans) {
        var inner = store;
        return new SessionManager(new io.vidocq.jakartaee.foy.spi.session.SessionStore() {
            @Override public java.util.Optional<jakarta.servlet.http.HttpSession> get(String id) { return inner.get(id); }
            @Override public void put(jakarta.servlet.http.HttpSession session) { inner.put(session); }
            @Override public void remove(String id) { inner.remove(id); }
            @Override public int size() { return inner.size(); }
            @Override public java.util.Collection<jakarta.servlet.http.HttpSession> sessions() {
                scans.incrementAndGet();
                return inner.sessions();
            }
        }, new VidocqServletContext("/"), 1800, limit);
    }

    /** A session a request created and that request ended authenticated, as {@code endSessionAccess} leaves it. */
    private static HttpSessionImpl loggedIn(SessionManager manager) {
        var session = manager.createForRequest();
        session.markAuthenticated();
        session.endAccess();
        return session;
    }

    /**
     * A flood while every session holds a login scans the sessions once, not at each refused creation, even while
     * the logged-in users keep sending requests between the refusals.
     */
    @Test
    void refusalsDoNotScanTheSessionsAgainWhileOnlyLoggedInRequestsEnd() {
        var scans = new java.util.concurrent.atomic.AtomicInteger();
        var manager = scanCounting(2, scans);
        var alice = loggedIn(manager);
        var bob = loggedIn(manager);

        for (int i = 0; i < 100; i++) {
            assertThrows(TooManySessionsException.class, manager::createNew);
            var request = manager.find(alice.getId());
            request.markAuthenticated();
            request.endAccess();
        }
        assertEquals(1, scans.get(), "the requests of a logged-in user make no session a candidate");

        bob.forgetLogin();
        assertDoesNotThrow(manager::createNew, "a logout lets the next creation look again");
        assertTrue(bob.isInvalidated());
        assertFalse(alice.isInvalidated());
    }

    /** A request that ends while its session holds no login does make it a candidate again. */
    @Test
    void aSessionThatEndsItsRequestWithoutALoginIsFoundByTheNextCreation() {
        var scans = new java.util.concurrent.atomic.AtomicInteger();
        var manager = scanCounting(2, scans);
        var alice = loggedIn(manager);
        var cart = manager.createForAuthenticatedRequest();
        cart.setAttribute("cart", "1");

        assertThrows(TooManySessionsException.class, manager::createNew, "the cart is in use by a caller");
        assertThrows(TooManySessionsException.class, manager::createNew);
        assertEquals(1, scans.get());

        cart.endAccess();
        assertDoesNotThrow(manager::createNew);
        assertTrue(cart.isInvalidated());
        assertFalse(alice.isInvalidated());
    }

    /** Removing the login note directly is a logout too: the next creation looks again. */
    @Test
    void removingTheLoginNoteLetsTheNextCreationLookAgain() {
        var scans = new java.util.concurrent.atomic.AtomicInteger();
        var manager = scanCounting(1, scans);
        var session = manager.createNew();
        join(manager, session);
        session.setAttribute("cart", "1");
        session.setNote(HttpSessionImpl.LOGIN_NOTE, "alice");
        assertThrows(TooManySessionsException.class, manager::createNew);

        session.removeNote(HttpSessionImpl.LOGIN_NOTE);

        assertDoesNotThrow(manager::createNew);
        assertTrue(session.isInvalidated());
        assertEquals(2, scans.get());
    }

    /** Point of the review: an invalidated session leaves the candidates without waiting for the reaper. */
    @Test
    void invalidatedSessionsLeaveTheCandidatesWithoutTheReaper() {
        var manager = manager(10);
        for (int i = 0; i < 5; i++) manager.createNew().invalidate();
        assertEquals(5, manager.evictionCandidates());

        for (int i = 0; i < 5; i++) manager.createNew();

        assertEquals(5, manager.evictionCandidates(), "the tenth creation dropped the invalidated ones");
    }

    /** BUG-20261219-53: an anonymous session in use does make room ({@link AnonymousSessionsInUseTest}). */
    @Test
    void aSessionInUseByAnAuthenticatedRequestIsNeverEvicted() {
        var manager = manager(2);
        var first = manager.createForAuthenticatedRequest();
        var second = manager.createForAuthenticatedRequest();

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
        first.setNote(HttpSessionImpl.LOGIN_NOTE, "alice");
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
        first.markAuthenticated();
        manager.changeSessionId(first);
        var second = manager.createNew();
        join(manager, second);
        second.markAuthenticated();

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
    void importedSessionsCountAndMakeRoomFirstWhenEmpty() {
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
        manager.createNew();
        assertEquals(2, destroyed.size(), "imported sessions are no longer new: with attributes, a second choice");
        assertFalse(created.isInvalidated(), "used since the import: the imported ones went first");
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
