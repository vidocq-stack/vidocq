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

import io.vidocq.jakartaee.foy.internal.HeldMonitor;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The application receives the very session object ({@code request.getSession()}), so a {@code synchronized} block of
 * its own on it, which a CDI container takes around the creation of a session-scoped bean, takes whatever monitor the
 * container uses. The container's own work on the session must not use that monitor: the other requests of the
 * session, the reaper, the session limits and the login bound go on while the application holds it.
 */
class ApplicationMonitorTest {

    private final InMemorySessionStore store = new InMemorySessionStore();

    private SessionManager manager(int maxSessionsPerPrincipal) {
        return new SessionManager(store, new VidocqServletContext("/"), 1800, 1000, maxSessionsPerPrincipal);
    }

    @Test
    void aRequestOfTheSessionBeginsAndEndsItsAccessWhileTheApplicationHoldsTheSession() throws Exception {
        var manager = manager(10);
        var session = manager.createNew();
        try (var _ = HeldMonitor.on(session)) {
            HeldMonitor.within("a request of the session", () -> {
                var found = manager.find(session.getId());
                assertEquals(session, found);
                found.endAccess();
            });
        }
    }

    @Test
    void theReaperExpiresAnotherSessionWhileTheApplicationHoldsOne() throws Exception {
        var manager = manager(10);
        var held = manager.createNew();
        var idle = manager.createNew();
        idle.setMaxInactiveInterval(1);
        try (var _ = HeldMonitor.on(held)) {
            HeldMonitor.within("the expiry pass", () -> manager.reap(System.currentTimeMillis() + 5_000));
            assertTrue(idle.isInvalidated(), "the idle session expired");
        }
    }

    @Test
    void theSessionLimitGoesThroughTheSessionsWhileTheApplicationHoldsOne() throws Exception {
        var manager = new SessionManager(store, new VidocqServletContext("/"), 1800, 2, 10);
        var held = manager.createNew();
        manager.createNew();
        try (var _ = HeldMonitor.on(held)) {
            // At the limit, a new session needs the pass that asks every session when it was last used.
            HeldMonitor.within("a creation at the limit", () -> assertNotNull(manager.createNew()));
        }
    }

    @Test
    void anInvalidationAndAnIdChangeNeedNoMonitorOfTheApplication() throws Exception {
        var manager = manager(10);
        var toChange = manager.createNew();
        var toEnd = manager.createNew();
        try (var _ = HeldMonitor.on(toChange); var _ = HeldMonitor.on(toEnd)) {
            HeldMonitor.within("an id change", () -> manager.changeSessionId(toChange));
            HeldMonitor.within("an invalidation", toEnd::invalidate);
            assertTrue(toEnd.isInvalidated());
            assertFalse(toChange.isInvalidated());
        }
    }

    /**
     * A thread that holds the session of the oldest login while it logs out or ends it, and a login of the same caller
     * that has to end that oldest session: each side needs what the other holds unless the application's monitor is
     * not the one the container takes. Neither may wait for the other for ever.
     */
    private void theLoginBoundAndTheApplicationOnTheOldestSessionDoNotWaitForEachOther(
            Consumer<HttpSessionImpl> applicationCall) throws Exception {
        var manager = manager(2);
        var oldest = login(manager, "alice");
        login(manager, "alice");
        var held = new java.util.concurrent.CountDownLatch(1);
        var go = new java.util.concurrent.CountDownLatch(1);
        var applicationFinished = new AtomicBoolean();
        var application = Thread.ofVirtual().start(() -> {
            synchronized (oldest) {
                held.countDown();
                awaitQuietly(go);
                try {
                    applicationCall.accept(oldest);
                } catch (IllegalStateException _) {
                    // The login bound ended the session first: nothing left to invalidate.
                }
                applicationFinished.set(true);
            }
        });
        held.await();
        var thirdLogin = Thread.ofVirtual().start(() -> login(manager, "alice"));
        // The login of the third session claims the oldest one; with the application's monitor taken by the
        // container, it waits for it, holding the login index.
        thirdLogin.join(Duration.ofMillis(300));
        go.countDown();

        assertTrue(thirdLogin.join(Duration.ofSeconds(5)), "the login waits for the application's monitor");
        assertTrue(application.join(Duration.ofSeconds(5)), "the application waits for the login index");
        assertTrue(applicationFinished.get());
        assertEquals(2, manager.sessionsHoldingTheLoginOf("alice"));
    }

    @Test
    void aLoginThatEndsTheOldestSessionAndAnInvalidationOfThatSessionByTheApplicationDoNotDeadlock()
            throws Exception {
        theLoginBoundAndTheApplicationOnTheOldestSessionDoNotWaitForEachOther(HttpSessionImpl::invalidate);
    }

    @Test
    void aLoginThatEndsTheOldestSessionAndALogoutOfThatSessionByTheApplicationDoNotDeadlock() throws Exception {
        theLoginBoundAndTheApplicationOnTheOldestSessionDoNotWaitForEachOther(HttpSessionImpl::forgetLogin);
    }

    private static HttpSessionImpl login(SessionManager manager, String caller) {
        var session = manager.createForRequest();
        session.markAuthenticated(caller);
        session.endAccess();
        return session;
    }

    private static void awaitQuietly(java.util.concurrent.CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
