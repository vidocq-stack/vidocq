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
package io.vidocq.huygens.cdi.vauban;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.huygens.core.internal.ContextCapture;
import io.vidocq.huygens.core.internal.HuygensManagedExecutorService;
import io.vidocq.vauban.core.container.VaubanContainer;
import io.vidocq.vauban.webcontexts.SessionStore;
import io.vidocq.vauban.webcontexts.WebContexts;
import io.vidocq.vauban.webcontexts.WebContextsExtension;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.context.SessionScoped;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * H2 (PLAN.md): the Vauban {@code ThreadContextProvider} — request and session contexts
 * captured on the submitting thread, bound on the execution thread, restored after.
 */
class VaubanThreadContextProviderTest {

    private static final long TIMEOUT_SECONDS = 5;

    @RequestScoped
    public static class RequestBean {
        private final String id = UUID.randomUUID().toString();

        public String id() {
            return id;
        }
    }

    @SessionScoped
    public static class SessionBean {
        private final String id = UUID.randomUUID().toString();

        public String id() {
            return id;
        }
    }

    /** Minimal in-memory session store for tests. */
    static final class MapSessionStore implements SessionStore {
        private final Map<String, Object> attributes = new ConcurrentHashMap<>();

        @Override
        public Object getAttribute(String name) {
            return attributes.get(name);
        }

        @Override
        public void setAttribute(String name, Object value) {
            attributes.put(name, value);
        }

        @Override
        public void removeAttribute(String name) {
            attributes.remove(name);
        }

        @Override
        public Collection<String> attributeNames() {
            return attributes.keySet();
        }
    }

    private VaubanContainer container;

    @BeforeEach
    void start() {
        container = VaubanContainer.builder()
                .addBeanClass(WebContextsExtension.class)
                .addBeanClass(RequestBean.class)
                .addBeanClass(SessionBean.class)
                .build();
    }

    @AfterEach
    void stop() {
        WebContexts.deactivateSession();
        container.close();
    }

    @Test
    void theTypeIsItsOwnIdentifier() {
        assertEquals(VaubanThreadContextProvider.TYPE, new VaubanThreadContextProvider().getThreadContextType());
    }

    @Test
    void theRequestContextPropagatesToAnotherThread() throws Exception {
        var provider = new VaubanThreadContextProvider();
        var requestContext = container.requestContext();
        requestContext.activate();
        try {
            var idOnA = container.select(RequestBean.class).id();
            var snapshot = provider.currentContext(Map.of());

            var seen = new AtomicReference<String>();
            var thread = Thread.ofVirtual().unstarted(() -> {
                var restorer = snapshot.begin();
                try {
                    seen.set(container.select(RequestBean.class).id());
                } finally {
                    restorer.endContext();
                }
            });
            thread.start();
            thread.join();

            assertEquals(idOnA, seen.get(), "the task thread sees the submitter's request instance");
            assertEquals(idOnA, container.select(RequestBean.class).id(), "the submitter is untouched");
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    void theSessionPropagatesToAnotherThread() throws Exception {
        var provider = new VaubanThreadContextProvider();
        var store = new MapSessionStore();
        WebContexts.activateSession(store);
        try {
            var idOnA = container.select(SessionBean.class).id();
            var snapshot = provider.currentContext(Map.of());

            var seen = new AtomicReference<String>();
            var thread = Thread.ofVirtual().unstarted(() -> {
                var restorer = snapshot.begin();
                try {
                    seen.set(container.select(SessionBean.class).id());
                } finally {
                    restorer.endContext();
                }
            });
            thread.start();
            thread.join();

            assertEquals(idOnA, seen.get(), "the task thread sees the submitter's session instance");
            assertSame(store, WebContexts.currentSession(), "the submitter keeps its session");
        } finally {
            WebContexts.deactivateSession();
        }
    }

    @Test
    void theExecutorRunsTasksUnderThePropagatedCdiContexts() throws Exception {
        var provider = new VaubanThreadContextProvider();
        var requestContext = container.requestContext();
        requestContext.activate();
        try (var executor = new HuygensManagedExecutorService(ContextCapture.of(List.of(provider)))) {
            var idOnA = container.select(RequestBean.class).id();
            var seen = executor.submit(() -> container.select(RequestBean.class).id())
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(idOnA, seen, "end to end: executor + provider + Vauban");
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    void clearedContextRunsTheTaskWithoutAnyCdiContext() throws Exception {
        var provider = new VaubanThreadContextProvider();
        var requestContext = container.requestContext();
        requestContext.activate();
        WebContexts.activateSession(new MapSessionStore());
        try {
            container.select(RequestBean.class).id();
            var snapshot = provider.clearedContext(Map.of());

            var thrown = new AtomicReference<Throwable>();
            var sessionSeen = new AtomicReference<SessionStore>();
            var thread = Thread.ofVirtual().unstarted(() -> {
                var restorer = snapshot.begin();
                try {
                    sessionSeen.set(WebContexts.currentSession());
                    container.select(RequestBean.class).id();
                } catch (Throwable t) {
                    thrown.set(t);
                } finally {
                    restorer.endContext();
                }
            });
            thread.start();
            thread.join();

            assertNull(sessionSeen.get(), "no session bound on the task thread");
            assertTrue(thrown.get() instanceof ContextNotActiveException,
                    "no request active on the task thread: " + thrown.get());
            assertNotNull(WebContexts.currentSession(), "the submitter keeps its session");
        } finally {
            requestContext.deactivate();
            WebContexts.deactivateSession();
        }
    }

    @Test
    void captureWithNoContextActiveRunsTheTaskWithoutOne() throws Exception {
        var provider = new VaubanThreadContextProvider();
        var snapshot = provider.currentContext(Map.of());

        var thrown = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().unstarted(() -> {
            var restorer = snapshot.begin();
            try {
                container.select(RequestBean.class).id();
            } catch (Throwable t) {
                thrown.set(t);
            } finally {
                restorer.endContext();
            }
        });
        thread.start();
        thread.join();

        assertTrue(thrown.get() instanceof ContextNotActiveException,
                "nothing was active on the submitter, nothing is active on the task thread: " + thrown.get());
    }
}
