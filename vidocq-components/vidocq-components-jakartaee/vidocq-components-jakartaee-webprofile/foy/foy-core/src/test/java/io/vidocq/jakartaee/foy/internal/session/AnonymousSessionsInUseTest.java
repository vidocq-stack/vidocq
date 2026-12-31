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
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BUG-20261219-53: at the live session limit, an anonymous session (no login, counted for no caller, used by no
 * authenticated request) makes room even while a request uses it, the least recently used first, once no idle session
 * can. A session that holds a login, or that an authenticated request uses, never ends under a request.
 */
class AnonymousSessionsInUseTest {

    private InMemorySessionStore store;
    /** How many times {@code sessionDestroyed} fired for each session object. */
    private final IdentityHashMap<HttpSession, AtomicInteger> destroyed = new IdentityHashMap<>();
    /** How many times an attribute value was unbound. */
    private final AtomicInteger unbound = new AtomicInteger();

    @BeforeEach
    void setUp() {
        store = new InMemorySessionStore();
        destroyed.clear();
        unbound.set(0);
    }

    private SessionManager manager(int maxActiveSessions) {
        var manager = new SessionManager(store, new VidocqServletContext("/"), 1800, maxActiveSessions);
        var registry = new ListenerRegistry();
        registry.register(new HttpSessionListener() {
            @Override public void sessionDestroyed(HttpSessionEvent se) {
                synchronized (destroyed) {
                    destroyed.computeIfAbsent(se.getSession(), _ -> new AtomicInteger()).incrementAndGet();
                }
            }
        });
        manager.setListenerRegistry(registry);
        return manager;
    }

    private int destroyedTimes(HttpSession session) {
        synchronized (destroyed) {
            var count = destroyed.get(session);
            return count == null ? 0 : count.get();
        }
    }

    /** A value that counts its bindings and unbindings, its own and all of them. */
    private final class Counted implements HttpSessionBindingListener {
        final AtomicInteger bindings = new AtomicInteger();
        final AtomicInteger unbindings = new AtomicInteger();

        @Override public void valueBound(HttpSessionBindingEvent event) { bindings.incrementAndGet(); }

        @Override public void valueUnbound(HttpSessionBindingEvent event) {
            unbindings.incrementAndGet();
            unbound.incrementAndGet();
        }
    }

    @Test
    void aTableFullOfAnonymousSessionsInUseMakesRoomFromTheLeastRecentlyUsed() {
        var manager = manager(3);
        var first = manager.createForRequest();
        var second = manager.createForRequest();
        var third = manager.createForRequest();

        var created = assertDoesNotThrow(manager::createNew, "a new visitor gets a session");

        assertTrue(first.isInvalidated(), "the least recently used session in use made room");
        assertEquals(1, destroyedTimes(first), "with its sessionDestroyed listeners, once");
        assertFalse(second.isInvalidated());
        assertFalse(third.isInvalidated());
        assertFalse(created.isInvalidated());
        assertEquals(3, store.size());
    }

    @Test
    void aSessionUsedMoreRecentlyIsKeptLonger() {
        var manager = manager(2);
        var first = manager.createForRequest();
        var second = manager.createForRequest();
        first.endAccess();
        assertSame(first, manager.find(first.getId()), "a second request on the first session");
        first.setAttribute("cart", "1");

        manager.createNew();

        assertTrue(second.isInvalidated(), "its request began before the first session's second one");
        assertFalse(first.isInvalidated());
    }

    @Test
    void anIdleAnonymousSessionMakesRoomBeforeOneInUse() {
        var manager = manager(2);
        var inUse = manager.createForRequest();
        var idle = manager.createForRequest();
        idle.endAccess();
        assertSame(idle, manager.find(idle.getId()));
        idle.setAttribute("cart", "1");
        idle.endAccess();

        manager.createNew();

        assertTrue(idle.isInvalidated(), "idle, it goes first, attributes included");
        assertFalse(inUse.isInvalidated(), "the older session in use is kept while an idle one can make room");
    }

    @Test
    void aSessionInUseThatHoldsALoginIsNeverEnded() {
        var manager = manager(2);
        var loggedIn = manager.createForRequest();
        loggedIn.setNote(HttpSessionImpl.LOGIN_NOTE, "alice");
        var marked = manager.createForRequest();
        marked.markAuthenticated();

        assertThrows(TooManySessionsException.class, manager::createNew);

        assertFalse(loggedIn.isInvalidated());
        assertFalse(marked.isInvalidated());
    }

    @Test
    void aSessionInUseCountedForACallerIsNeverEnded() {
        var manager = manager(1);
        var counted = manager.createForRequest();
        counted.markAuthenticated("alice");
        assertEquals("alice", counted.loginCaller);

        assertThrows(TooManySessionsException.class, manager::createNew);
        assertFalse(counted.isInvalidated());
    }

    @Test
    void aSessionAnAuthenticatedRequestUsesIsNeverEndedWhileItRuns() {
        var manager = manager(2);
        var created = manager.createForAuthenticatedRequest();
        var found = manager.createForRequest();
        found.endAccess();
        assertSame(found, manager.find(found.getId()));
        assertTrue(found.useByCaller(), "a request with a caller uses it");

        assertThrows(TooManySessionsException.class, manager::createNew, "no session logged in yet, both protected");
        assertFalse(created.isInvalidated());
        assertFalse(found.isInvalidated());

        found.endAccess();
        assertDoesNotThrow(manager::createNew, "its request ended without a login: idle, anonymous, it makes room");
        assertTrue(found.isInvalidated());
        assertFalse(created.isInvalidated());
    }

    @Test
    void aSessionWhoseEndWasClaimedCannotBeProtectedAnyMore() {
        var manager = manager(1);
        var session = manager.createForRequest();
        manager.createNew();

        assertTrue(session.isGone(), "ended while a request used it");
        assertFalse(session.useByCaller(), "a request that authenticates afterwards cannot keep it");
    }

    @Test
    void theRequestOfASessionEndedInUseSeesItInvalidatedAndEndsCleanly() {
        var manager = manager(1);
        var session = manager.createForRequest();
        session.setAttribute("value", new Counted());

        manager.createNew();

        assertTrue(session.isInvalidated());
        assertTrue(session.isGone());
        assertEquals(1, unbound.get(), "its attributes are unbound, once");
        assertThrows(IllegalStateException.class, () -> session.getAttribute("value"),
                "the application holding it sees an invalidated session");
        assertThrows(IllegalStateException.class, session::invalidate, "and cannot end it a second time");
        assertDoesNotThrow(session::endAccess, "the request still ends its access");
        session.markAuthenticated("alice");
        assertNull(session.loginCaller, "a dead session is never counted for a caller");
        assertEquals(1, destroyedTimes(session), "sessionDestroyed fired once");
        assertEquals(1, store.size(), "it left the store, and its place went to the new session");
    }

    @Test
    void aSessionThatIdChangesIsNotEndedInUse() {
        var manager = manager(1);
        var session = manager.createForRequest();
        session.beginIdChange();
        try {
            assertThrows(TooManySessionsException.class, manager::createNew);
        } finally {
            session.endIdChange();
        }
        assertFalse(session.isInvalidated());
        assertDoesNotThrow(manager::createNew);
        assertTrue(session.isInvalidated());
    }

    /** A manager of {@code limit} sessions whose store counts its scans in {@code scans}. */
    private SessionManager scanCounting(int limit, AtomicInteger scans) {
        var inner = store;
        var manager = new SessionManager(new io.vidocq.jakartaee.foy.spi.session.SessionStore() {
            @Override public java.util.Optional<HttpSession> get(String id) { return inner.get(id); }
            @Override public void put(HttpSession session) { inner.put(session); }
            @Override public void remove(String id) { inner.remove(id); }
            @Override public int size() { return inner.size(); }
            @Override public java.util.Collection<HttpSession> sessions() {
                scans.incrementAndGet();
                return inner.sessions();
            }
        }, new VidocqServletContext("/"), 1800, limit);
        manager.setListenerRegistry(new ListenerRegistry());
        return manager;
    }

    /** Refusals while every session holds a login and is in use scan the sessions once. */
    @Test
    void refusalsDoNotScanAgainWhileEverySessionInUseHoldsALogin() {
        var scans = new AtomicInteger();
        var manager = scanCounting(2, scans);
        var alice = manager.createForRequest();
        alice.markAuthenticated();
        var bob = manager.createForRequest();
        bob.markAuthenticated();

        for (int i = 0; i < 50; i++) assertThrows(TooManySessionsException.class, manager::createNew);
        assertEquals(1, scans.get());

        bob.forgetLogin();
        assertDoesNotThrow(manager::createNew, "logged out in use, it is anonymous: the next creation looks again");
        assertTrue(bob.isInvalidated());
        assertFalse(alice.isInvalidated());
    }

    @Test
    void anAnonymousSessionCreatedInUseAfterAnEmptyScanIsFoundByTheNextCreation() {
        var scans = new AtomicInteger();
        var manager = scanCounting(2, scans);
        var alice = manager.createForRequest();
        alice.markAuthenticated();
        var bob = manager.createForRequest();
        bob.markAuthenticated();
        assertThrows(TooManySessionsException.class, manager::createNew);

        bob.invalidate();
        var anonymous = manager.createForRequest();

        assertDoesNotThrow(manager::createNew);
        assertTrue(anonymous.isInvalidated());
        assertFalse(alice.isInvalidated());
    }

    /** One request of {@link #concurrentEvictionsOfSessionsInUseEndEachSessionOnce}: what it did and saw. */
    private record Use(HttpSessionImpl session, Counted value, boolean set, boolean sawItEnd) {}

    /** Arrives at {@code together} and waits, at most 10 seconds, for every other request of the round. */
    private static void meet(java.util.concurrent.Phaser together) throws Exception {
        together.awaitAdvanceInterruptibly(together.arrive(), 10, TimeUnit.SECONDS);
    }

    /**
     * One request: creates its session, sets a value, then waits for every other request of the round to have created
     * its own while it holds its session in use; then sometimes invalidates it, and tells whether it ended under it.
     */
    private Use use(SessionManager manager, int i, java.util.concurrent.Phaser together) throws Exception {
        HttpSessionImpl session;
        try {
            session = manager.createForRequest();
        } catch (TooManySessionsException e) {
            meet(together);
            throw e;
        }
        var value = new Counted();
        boolean set = false;
        boolean invalidatedItself = false;
        try {
            session.setAttribute("value", value);
            set = true;
        } catch (IllegalStateException _) {
            // Ended by another request's creation meanwhile: what the application sees.
        }
        meet(together);
        try {
            if (i % 5 == 0) {
                session.invalidate();
                invalidatedItself = true;
            }
        } catch (IllegalStateException _) {
            // Ended by another request's creation meanwhile.
        }
        boolean sawItEnd = !invalidatedItself && session.isGone();
        session.endAccess();
        return new Use(session, value, set, sawItEnd);
    }

    /**
     * Requests on virtual threads, four times as many as the limit, hold their anonymous sessions in use, set a value,
     * sometimes invalidate them, while the other requests' creations end them to make room: sessions do end under
     * their requests, no session ends twice, every value set is unbound exactly once if and only if its session ended,
     * and the count of live sessions stays exact.
     */
    @Test
    void concurrentEvictionsOfSessionsInUseEndEachSessionOnce() throws Exception {
        int limit = 4;
        int threads = 16;
        int requests = 300;
        var manager = manager(limit);
        var start = new CountDownLatch(1);
        var refused = new AtomicInteger();
        var together = new java.util.concurrent.Phaser(threads);
        var uses = java.util.Collections.synchronizedList(new ArrayList<Use>());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                tasks.add(executor.submit(() -> {
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    for (int i = 0; i < requests; i++) {
                        try {
                            uses.add(use(manager, i, together));
                        } catch (TooManySessionsException _) {
                            // Every place held by a session still being created: refused, as it may be.
                            refused.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var task : tasks) task.get(60, TimeUnit.SECONDS);
        }

        // With four places and sixteen creations at once, a place often belongs to a session still being created,
        // which makes no room: those creations are refused. What matters is that sessions in use do make room.
        assertTrue(uses.stream().anyMatch(Use::sawItEnd), "sessions ended while their requests ran");
        assertEquals(threads * requests, uses.size() + refused.get());
        for (var use : uses) {
            var session = use.session();
            assertEquals(session.isInvalidated() ? 1 : 0, destroyedTimes(session), "ended once, or not at all");
            if (use.sawItEnd()) assertTrue(session.isInvalidated());
            int expectedBindings = use.set() ? 1 : 0;
            assertEquals(expectedBindings, use.value().bindings.get());
            assertEquals(session.isInvalidated() ? expectedBindings : 0, use.value().unbindings.get(),
                    "a value set is unbound once when its session ends, and only then");
        }
        long live = uses.stream().filter(u -> !u.session().isInvalidated()).count();
        assertEquals(store.size(), live);
        assertTrue(live <= limit, "never beyond the limit: " + live);

        // The count of live sessions is exact: the free places take new sessions without ending any.
        long ended = uses.size() - live;
        for (int i = 0; i < limit - live; i++) manager.createForRequest();
        assertEquals(ended, uses.stream().filter(u -> u.session().isInvalidated()).count());
        assertEquals(limit, store.size());
    }

    /**
     * Between the claim of the end and its completion, while the {@code sessionDestroyed} listeners run on the
     * creating thread, the request that used the session cannot change its attributes any more: a value set then
     * would never be unbound. The listeners of the end still can.
     */
    @Test
    void theRequestCannotChangeTheAttributesWhileItsSessionEnds() throws Exception {
        var ending = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var listenerWrote = new AtomicInteger();
        var manager = new SessionManager(store, new VidocqServletContext("/"), 1800, 1);
        var registry = new ListenerRegistry();
        registry.register(new HttpSessionListener() {
            @Override public void sessionDestroyed(HttpSessionEvent se) {
                se.getSession().setAttribute("byListener", "x");
                listenerWrote.incrementAndGet();
                ending.countDown();
                try {
                    assertTrue(resume.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        manager.setListenerRegistry(registry);
        var session = manager.createForRequest();
        session.setAttribute("kept", "1");
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<HttpSessionImpl> creation = executor.submit(manager::createNew);
            assertTrue(ending.await(10, TimeUnit.SECONDS));
            try {
                var late = new Counted();
                assertThrows(IllegalStateException.class, () -> session.setAttribute("late", late));
                assertThrows(IllegalStateException.class, () -> session.removeAttribute("kept"));
                assertEquals(0, late.bindings.get(), "never bound");
                assertEquals("1", session.getAttribute("kept"), "reads still work until the end completes");
            } finally {
                resume.countDown();
            }
            assertFalse(creation.get(10, TimeUnit.SECONDS).isInvalidated());
        }
        assertEquals(1, listenerWrote.get(), "the listener of the end wrote");
        assertTrue(session.isInvalidated());
        assertThrows(IllegalStateException.class, () -> session.setAttribute("after", "x"));
        session.endAccess();
        assertEquals(1, store.size());
    }

    /**
     * An eviction while the request of the session runs on another virtual thread: the request keeps running, sees
     * the invalidation, and ends; the session ended once.
     */
    @Test
    void anEvictionDuringAnActiveRequestOnAnotherThread() throws Exception {
        var manager = manager(1);
        var holding = new CountDownLatch(1);
        var evicted = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> request = executor.submit(() -> {
                var session = manager.createForRequest();
                session.setAttribute("value", new Counted());
                holding.countDown();
                assertTrue(evicted.await(10, TimeUnit.SECONDS));
                String seen;
                try {
                    session.setAttribute("late", "x");
                    seen = "kept";
                } catch (IllegalStateException _) {
                    seen = "invalidated";
                }
                session.endAccess();
                return seen + " gone=" + session.isGone() + " destroyed=" + destroyedTimes(session);
            });
            assertTrue(holding.await(10, TimeUnit.SECONDS));
            var created = manager.createNew();
            evicted.countDown();

            assertEquals("invalidated gone=true destroyed=1", request.get(10, TimeUnit.SECONDS));
            assertFalse(created.isInvalidated());
            assertEquals(1, unbound.get());
            assertEquals(1, store.size());
        }
    }
}
