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
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261214-16: the sessions that hold the login of one caller are bounded. When a caller logs in once more than
 * {@code maxSessionsPerPrincipal}, the oldest session that holds its login ends, with the listeners of an
 * invalidation, so that one account can no longer fill the live session limit with sessions that never make room.
 */
class SessionsPerCallerTest {

    private final InMemorySessionStore store = new InMemorySessionStore();
    private final Queue<String> destroyed = new ConcurrentLinkedQueue<>();
    private final Queue<String> unbound = new ConcurrentLinkedQueue<>();

    private SessionManager manager(int maxActiveSessions, int maxSessionsPerPrincipal) {
        var manager = new SessionManager(store, new VidocqServletContext("/"), 1800, maxActiveSessions,
                maxSessionsPerPrincipal);
        var registry = new ListenerRegistry();
        registry.register(new HttpSessionListener() {
            @Override public void sessionDestroyed(HttpSessionEvent se) { destroyed.add(se.getSession().getId()); }
        });
        manager.setListenerRegistry(registry);
        return manager;
    }

    /** A request without the session cookie that logs {@code caller} in: a new session that holds its login. */
    private HttpSessionImpl login(SessionManager manager, String caller) {
        var session = manager.createForRequest();
        session.setAttribute("bound", new Unbinding(session.getId()));
        session.markAuthenticated(caller);
        session.endAccess();
        return session;
    }

    /** An attribute that records its unbinding, by the id of the session it was bound to. */
    private final class Unbinding implements HttpSessionBindingListener {
        private final String sessionId;

        Unbinding(String sessionId) { this.sessionId = sessionId; }

        @Override public void valueUnbound(HttpSessionBindingEvent event) { unbound.add(sessionId); }
    }

    @Test
    void aCapBelowOneOtherThanMinusOneIsRefused() {
        var context = new VidocqServletContext("/");
        assertThrows(IllegalArgumentException.class, () -> new SessionManager(store, context, 1800, 100, 0));
        assertThrows(IllegalArgumentException.class, () -> new SessionManager(store, context, 1800, 100, -2));
        assertDoesNotThrow(() -> new SessionManager(store, context, 1800, 100, -1));
        assertEquals(10, new SessionManager(store, context, 1800).maxSessionsPerPrincipal(), "10 by default");
    }

    @Test
    void aLoginBeyondTheCapEndsTheOldestSessionOfThatCaller() {
        var manager = manager(100, 3);
        var first = login(manager, "alice");
        var second = login(manager, "alice");
        var third = login(manager, "alice");

        var fourth = login(manager, "alice");

        assertTrue(first.isInvalidated(), "the oldest login of alice ends");
        assertEquals(List.of(first.getId()), List.copyOf(destroyed), "its sessionDestroyed listeners run once");
        assertEquals(List.of(first.getId()), List.copyOf(unbound), "its attributes are unbound once");
        assertFalse(second.isInvalidated());
        assertFalse(third.isInvalidated());
        assertFalse(fourth.isInvalidated());
        assertEquals(3, store.size(), "the ended session left the store");
        assertEquals(3, manager.sessionsHoldingTheLoginOf("alice"));
    }

    @Test
    void theSessionsOfOtherCallersAreUntouched() {
        var manager = manager(100, 2);
        var bob = login(manager, "bob");
        var carol = login(manager, "carol");
        var anonymous = manager.createNew();

        for (int i = 0; i < 20; i++) login(manager, "alice");

        assertFalse(bob.isInvalidated());
        assertFalse(carol.isInvalidated());
        assertFalse(anonymous.isInvalidated());
        assertEquals(2, manager.sessionsHoldingTheLoginOf("alice"));
        assertEquals(5, store.size(), "two of alice, bob, carol and the anonymous one");
    }

    @Test
    void theRequestsOfALoggedInSessionCountItOnce() {
        var manager = manager(100, 2);
        var session = login(manager, "alice");
        var other = login(manager, "alice");

        for (int i = 0; i < 10; i++) {
            var request = manager.find(session.getId());
            request.markAuthenticated("alice");
            request.endAccess();
        }

        assertFalse(session.isInvalidated());
        assertFalse(other.isInvalidated());
        assertEquals(2, manager.sessionsHoldingTheLoginOf("alice"));
    }

    @Test
    void aMarkWithoutACallerLeavesTheSessionOutOfTheCount() {
        var manager = manager(100, 1);
        var unnamed = manager.createNew();
        unnamed.markAuthenticated();
        var named = login(manager, "alice");

        login(manager, "alice");

        assertFalse(unnamed.isInvalidated(), "a login whose caller nobody named is not counted");
        assertTrue(named.isInvalidated());
    }

    @Test
    void aSessionThatLogsInAsAnotherCallerMovesToItsCount() {
        var manager = manager(100, 1);
        var session = login(manager, "alice");

        session.markAuthenticated("bob");

        assertEquals(0, manager.sessionsHoldingTheLoginOf("alice"));
        assertEquals(1, manager.sessionsHoldingTheLoginOf("bob"));
        assertEquals(1, manager.trackedCallers(), "alice, without a session, is no longer tracked");
        var alice = login(manager, "alice");
        assertFalse(session.isInvalidated(), "no longer a session of alice");
        assertFalse(alice.isInvalidated());
    }

    @Test
    void anIdChangeKeepsTheSessionInTheCount() {
        var manager = manager(100, 1);
        var session = login(manager, "alice");
        manager.changeSessionId(session);

        var next = login(manager, "alice");

        assertTrue(session.isInvalidated(), "the renamed session is still the oldest login of alice");
        assertFalse(next.isInvalidated());
        assertEquals(1, store.size());
    }

    @Test
    void anInvalidationLogoutOrExpiryForgetsTheSession() {
        var manager = manager(100, 10);
        var invalidated = login(manager, "alice");
        var loggedOut = login(manager, "bob");
        var noteRemoved = login(manager, "carol");
        var expired = login(manager, "dave");
        expired.setMaxInactiveInterval(1);

        invalidated.invalidate();
        loggedOut.forgetLogin();
        noteRemoved.removeNote(HttpSessionImpl.AUTHENTICATED_NOTE);
        manager.reap(System.currentTimeMillis() + 1_200);

        assertTrue(expired.isInvalidated());
        assertEquals(0, manager.sessionsHoldingTheLoginOf("alice"));
        assertEquals(0, manager.sessionsHoldingTheLoginOf("bob"));
        assertEquals(0, manager.sessionsHoldingTheLoginOf("carol"));
        assertEquals(0, manager.sessionsHoldingTheLoginOf("dave"));
        assertEquals(0, manager.trackedCallers(), "no entry is left for a caller without a session");
    }

    @Test
    void aLogoutThenALoginCountsTheSessionAgain() {
        var manager = manager(100, 1);
        var session = login(manager, "alice");
        session.forgetLogin();
        var other = login(manager, "alice");
        assertFalse(session.isInvalidated(), "logged out: no longer counted");

        session.markAuthenticated("alice");

        assertTrue(other.isInvalidated(), "the session that logged in again is the newest login");
        assertFalse(session.isInvalidated());
    }

    /**
     * A session whose invalidation was claimed (by an eviction, or by the application) whose request then ends as the
     * same caller is not counted again, and pushes no other session of that caller out.
     */
    @Test
    void aSessionClaimedForInvalidationIsNeverCountedAgain() {
        var manager = manager(100, 2);
        var first = login(manager, "alice");
        var second = login(manager, "alice");
        var ending = manager.createForRequest();
        assertTrue(ending.claimInvalidation(), "its invalidation is claimed, its listeners not run yet");

        ending.markAuthenticated("alice");

        assertFalse(first.isInvalidated(), "no session of alice is pushed out");
        assertFalse(second.isInvalidated());
        assertEquals(2, manager.sessionsHoldingTheLoginOf("alice"));
        ending.completeInvalidation();
        assertEquals(1, manager.trackedCallers(), "only alice is tracked");
    }

    /** Requests in flight of a caller beyond the bound: none of its sessions in use is ended under them. */
    @Test
    void aSessionInUseIsNeverEndedByTheBound() {
        var manager = manager(100, 2);
        var first = manager.createForRequest();
        first.markAuthenticated("alice");
        var second = manager.createForRequest();
        second.markAuthenticated("alice");
        var third = manager.createForRequest();
        third.markAuthenticated("alice");

        assertFalse(first.isInvalidated(), "in use: spared");
        assertFalse(second.isInvalidated());
        assertFalse(third.isInvalidated());
        assertEquals(3, manager.sessionsHoldingTheLoginOf("alice"), "briefly beyond the bound while they run");

        first.endAccess();
        second.endAccess();
        var fourth = login(manager, "alice");

        assertTrue(first.isInvalidated(), "idle now, the oldest ones end");
        assertTrue(second.isInvalidated());
        assertFalse(third.isInvalidated(), "still in use");
        assertFalse(fourth.isInvalidated());
        assertEquals(2, manager.sessionsHoldingTheLoginOf("alice"));
    }

    /** A caller left beyond the bound gets back within it at the end of its next request. */
    @Test
    void theNextRequestEndAppliesTheBoundAgain() {
        var manager = manager(100, 2);
        var first = manager.createForRequest();
        first.markAuthenticated("alice");
        var second = manager.createForRequest();
        second.markAuthenticated("alice");
        var third = manager.createForRequest();
        third.markAuthenticated("alice");
        first.endAccess();
        second.endAccess();

        third.markAuthenticated("alice");
        third.endAccess();

        assertTrue(first.isInvalidated(), "the oldest idle one ends");
        assertFalse(second.isInvalidated());
        assertFalse(third.isInvalidated());
        assertEquals(2, manager.sessionsHoldingTheLoginOf("alice"));
    }

    @Test
    void theCloseForgetsEveryCaller() {
        var manager = manager(100, 10);
        login(manager, "alice");
        login(manager, "bob");

        manager.close();

        assertEquals(0, manager.trackedCallers());
    }

    @Test
    void minusOneLiftsTheCap() {
        var manager = manager(100, -1);
        List<HttpSessionImpl> sessions = new ArrayList<>();
        for (int i = 0; i < 30; i++) sessions.add(login(manager, "alice"));

        assertTrue(sessions.stream().noneMatch(HttpSessionImpl::isInvalidated));
        assertEquals(30, store.size());
    }

    /**
     * One account that logs in again and again without the cookie, at a live session limit of 50, no longer fills
     * it: another caller still gets a session and logs in.
     */
    @Test
    void oneCallerNoLongerFillsTheLiveSessionLimit() {
        var manager = manager(50, 10);
        for (int i = 0; i < 1_000; i++) assertDoesNotThrow(() -> login(manager, "alice"));

        assertEquals(10, manager.sessionsHoldingTheLoginOf("alice"));
        assertDoesNotThrow(() -> login(manager, "bob"));
        assertEquals(11, store.size());
        assertEquals(990, destroyed.size(), "each ended session fired sessionDestroyed once");
    }

    /**
     * Concurrent logins of one caller never leave more sessions of it than the cap, end each extra session once, and
     * never meet the live session limit while it has room for the requests in flight.
     */
    @Test
    void concurrentLoginsOfOneCallerStayWithinTheCap() throws Exception {
        int threads = 8;
        int loginsPerThread = 250;
        var manager = manager(50, 10);
        var start = new CountDownLatch(1);
        List<Future<?>> done = new ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int t = 0; t < threads; t++) {
                done.add(executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < loginsPerThread; i++) {
                        login(manager, "alice");
                        assertTrue(manager.sessionsHoldingTheLoginOf("alice") <= 10);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : done) f.get();
        }

        assertEquals(10, manager.sessionsHoldingTheLoginOf("alice"));
        assertEquals(10, store.size(), "every extra session left the store and the count");
        assertEquals(threads * loginsPerThread - 10, destroyed.size());
        assertEquals(destroyed.size(), destroyed.stream().distinct().count(), "no session ended twice");
        assertEquals(destroyed.size(), unbound.size());
        assertDoesNotThrow(() -> login(manager, "bob"));
    }

    /** A session ended at the same time as its caller logs in elsewhere leaves no entry behind. */
    @Test
    void anInvalidationRacingALoginLeavesNoEntryBehind() throws Exception {
        var manager = manager(-1, 2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 200; round++) {
                var session = manager.createNew();
                var ready = new CountDownLatch(1);
                var logs = executor.submit(() -> {
                    ready.await();
                    session.markAuthenticated("alice");
                    return null;
                });
                var ends = executor.submit(() -> {
                    ready.await();
                    session.invalidate();
                    return null;
                });
                ready.countDown();
                logs.get(5, TimeUnit.SECONDS);
                ends.get(5, TimeUnit.SECONDS);
            }
        }

        assertEquals(0, manager.sessionsHoldingTheLoginOf("alice"));
        assertEquals(0, manager.trackedCallers());
    }
}
