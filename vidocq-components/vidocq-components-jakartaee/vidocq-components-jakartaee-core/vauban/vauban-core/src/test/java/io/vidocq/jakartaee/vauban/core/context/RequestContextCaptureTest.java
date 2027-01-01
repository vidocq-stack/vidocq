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
package io.vidocq.jakartaee.vauban.core.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.BeforeDestroyed;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.RequestScoped;
import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A request captured on one thread can be bound on another: the binding shares the captured
 * request's instances, under its lock, without owning them (Vidocq/vauban#280).
 */
@DisplayName("RequestContext: capture a request and bind it on another thread")
class RequestContextCaptureTest {

    @RequestScoped
    public static class RequestBean {
        static final AtomicInteger created = new AtomicInteger();
        static final AtomicInteger destroyed = new AtomicInteger();

        private int id;

        @PostConstruct
        void init() {
            id = created.incrementAndGet();
        }

        @PreDestroy
        void done() {
            destroyed.incrementAndGet();
        }

        public int id() {
            return id;
        }
    }

    private VaubanContainer container;

    @BeforeEach
    void start() {
        RequestBean.created.set(0);
        RequestBean.destroyed.set(0);
        container = VaubanContainer.builder().addBeanClass(RequestBean.class).build();
    }

    @AfterEach
    void stop() {
        container.close();
    }

    @Test
    @DisplayName("a request bound on another thread shares its instances")
    void aBoundRequestSharesItsInstancesOnAnotherThread() throws InterruptedException {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);
        requestContext.activate();
        try {
            var captured = requestContext.capture();
            assertEquals(1, bean.id(), "the submitting thread sees the instance");

            var ids = new int[1];
            var thread = Thread.ofVirtual().unstarted(() -> {
                try (var binding = requestContext.bind(captured)) {
                    ids[0] = bean.id();
                }
            });
            thread.start();
            thread.join();
            assertEquals(1, ids[0], "the other thread sees the same instance");
            assertEquals(1, RequestBean.created.get(), "one instance created");
        } finally {
            requestContext.deactivate();
        }
        assertEquals(1, RequestBean.destroyed.get(), "the instance is destroyed with the request");
    }

    @Test
    @DisplayName("a binding wins over the scope-bound request")
    void bindingWinsOverTheScopeBoundRequest() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);
        requestContext.activate();
        try {
            var captured = requestContext.capture();
            assertEquals(1, bean.id(), "the imperative request has its instance");

            requestContext.runInScope(() -> {
                try (var binding = requestContext.bind(captured)) {
                    assertEquals(1, bean.id(), "the binding wins: the captured instance is seen");
                }
                assertEquals(2, bean.id(), "the scope request is seen again after the binding closes");
            });
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("closing a binding restores the previous request")
    void closingRestoresThePreviousRequest() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        requestContext.activate();
        RequestContext.Captured ended;
        try {
            ended = requestContext.capture();
            assertEquals(1, bean.id());
        } finally {
            requestContext.deactivate();
        }

        requestContext.activate();
        try {
            assertEquals(2, bean.id(), "a new request has its own instance");
            try (var binding = requestContext.bind(ended)) {
                assertThrows(ContextNotActiveException.class, bean::id, "the ended captured request is seen");
            }
            assertEquals(2, bean.id(), "the previous request is restored");
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("a scope opened inside a binding takes over")
    void aScopeOpenedInsideABindingTakesOver() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        requestContext.activate();
        RequestContext.Captured ended;
        try {
            ended = requestContext.capture();
            assertEquals(1, bean.id());
        } finally {
            requestContext.deactivate();
        }

        try (var binding = requestContext.bind(ended)) {
            assertThrows(ContextNotActiveException.class, bean::id, "the binding's ended request is seen");
            requestContext.runInScope(() -> {
                assertEquals(2, bean.id(), "the scope request takes over");
            });
            assertThrows(ContextNotActiveException.class, bean::id, "the binding is visible again");
        }
    }

    @Test
    @DisplayName("Captured.NONE leaves the context inactive")
    void noneLeavesTheContextInactive() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        assertFalse(requestContext.isActive());
        var captured = requestContext.capture();
        assertSame(RequestContext.Captured.NONE, captured, "capture() when not active gives NONE");

        try (var binding = requestContext.bind(captured)) {
            assertFalse(requestContext.isActive(), "the context is inactive inside the binding");
            assertThrows(ContextNotActiveException.class, bean::id);
        }
    }

    @Test
    @DisplayName("an ended captured request throws ContextNotActiveException on another thread")
    void anEndedRequestThrowsContextNotActive() throws InterruptedException {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        requestContext.activate();
        RequestContext.Captured ended;
        try {
            ended = requestContext.capture();
            assertEquals(1, bean.id());
        } finally {
            requestContext.deactivate();
        }

        var thread = Thread.ofVirtual().unstarted(() -> {
            try (var binding = requestContext.bind(ended)) {
                assertFalse(requestContext.isActive(), "the ended request stays ended");
                assertThrows(ContextNotActiveException.class, bean::id);
            }
        });
        thread.start();
        thread.join();
    }

    @Test
    @DisplayName("deactivate() on a captured request keeps its instances")
    void deactivatingACapturedRequestKeepsItsInstances() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        requestContext.activate();
        try {
            var captured = requestContext.capture();
            assertEquals(1, bean.id());

            try (var binding = requestContext.bind(captured)) {
                requestContext.deactivate();
                assertTrue(requestContext.isActive(), "the captured request is still active");
                assertEquals(1, bean.id(), "the instances are kept");
            }

            assertEquals(1, bean.id(), "the request is still active after the binding closes");
        } finally {
            requestContext.deactivate();
        }
        assertEquals(1, RequestBean.destroyed.get(), "the instance is destroyed with the real deactivation");
    }

    @Test
    @DisplayName("activate() over an ended captured request makes a new one")
    void activatingOverAnEndedRequestMakesANewOne() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        requestContext.activate();
        RequestContext.Captured ended;
        try {
            ended = requestContext.capture();
            assertEquals(1, bean.id());
        } finally {
            requestContext.deactivate();
        }

        try (var binding = requestContext.bind(ended)) {
            assertThrows(ContextNotActiveException.class, bean::id);
            requestContext.activate();
            assertTrue(requestContext.isActive(), "the frame owns a new active request");
            assertEquals(2, bean.id(), "a new instance is created");
        }
        assertEquals(2, RequestBean.destroyed.get(), "both instances are destroyed");
        assertFalse(requestContext.isActive(), "the context is inactive after the binding closes");
    }

    @Test
    @DisplayName("a request activated inside a binding is destroyed on close")
    void aRequestActivatedInsideABindingIsDestroyedOnClose() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        try (var binding = requestContext.bind(RequestContext.Captured.NONE)) {
            assertFalse(requestContext.isActive());

            requestContext.activate();
            assertTrue(requestContext.isActive());
            assertEquals(1, bean.id());
            assertEquals(1, RequestBean.created.get());
            assertEquals(0, RequestBean.destroyed.get(), "not destroyed yet");
        }

        assertEquals(1, RequestBean.destroyed.get(), "the owned instance is destroyed on close");
        assertFalse(requestContext.isActive(), "the context is inactive after close");
    }

    @Test
    @DisplayName("closing a binding twice is rejected")
    void closingTwiceIsRejected() {
        var requestContext = container.requestContext();
        requestContext.activate();
        try {
            var captured = requestContext.capture();
            var binding = requestContext.bind(captured);
            binding.close();
            assertThrows(IllegalStateException.class, binding::close, "a second close() is rejected");
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("closing a binding on another thread is rejected")
    void closingOnAnotherThreadIsRejected() throws InterruptedException {
        var requestContext = container.requestContext();
        requestContext.activate();
        try {
            var captured = requestContext.capture();
            var binding = requestContext.bind(captured);

            var exception = new AtomicReference<Throwable>();
            var thread = Thread.ofVirtual().unstarted(() -> {
                try {
                    binding.close();
                } catch (Throwable t) {
                    exception.set(t);
                }
            });
            thread.start();
            thread.join();

            assertInstanceOf(IllegalStateException.class, exception.get(), "close() on another thread is rejected");
            binding.close(); // still valid on the binding thread
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("nested bindings restore in order")
    void nestedBindingsRestoreInOrder() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        requestContext.activate();
        try {
            var captured = requestContext.capture();
            assertEquals(1, bean.id(), "the imperative request is active");

            var bindingA = requestContext.bind(captured);
            assertEquals(1, bean.id(), "the first binding sees the captured request");

            var bindingNone = requestContext.bind(RequestContext.Captured.NONE);
            assertThrows(ContextNotActiveException.class, bean::id, "the second binding (NONE) is inactive");

            bindingNone.close();
            assertEquals(1, bean.id(), "the first binding is restored");

            bindingA.close();
            assertEquals(1, bean.id(), "the imperative request is visible again");
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("activate() inside a binding with an active captured request fires no event")
    void activateInsideABindingWithActiveCaptureFiresNoEvent() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);
        requestContext.activate();
        try {
            var captured = requestContext.capture();
            assertEquals(1, bean.id(), "the captured request has its instance");

            List<Annotation> events = new ArrayList<>();
            try (var binding = requestContext.bind(captured)) {
                requestContext.lifecycleEvents(events::add);
                requestContext.activate();
                assertTrue(events.isEmpty(), "activate() on an active captured request fires no event");
            }
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("deactivate() inside a binding does not touch the thread's own activation")
    void deactivateInsideABindingKeepsTheThreadActivation() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        requestContext.activate();
        try {
            assertEquals(1, bean.id(), "the thread's own request has its instance");

            var binding = requestContext.bind(RequestContext.Captured.NONE);
            try {
                requestContext.activate();
                assertTrue(requestContext.isActive(), "the frame owns a new active request");
                assertEquals(2, bean.id(), "the frame's request has its own instance");

                requestContext.deactivate();
                assertFalse(requestContext.isActive(), "the frame's request is ended");
            } finally {
                binding.close();
            }

            assertTrue(requestContext.isActive(), "the thread's own request is still active");
            assertEquals(1, bean.id(), "the thread's own instance is still there");
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("closing a binding that is not the innermost one is rejected")
    void closingANonInnermostBindingIsRejected() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        requestContext.activate();
        try {
            var captured = requestContext.capture();
            var bindingA = requestContext.bind(captured);
            var bindingB = requestContext.bind(captured);

            assertThrows(IllegalStateException.class, bindingA::close, "closing the outer binding is rejected");
            assertEquals(1, bean.id(), "the inner binding is still in place");

            bindingB.close();
            assertEquals(1, bean.id(), "the outer binding is restored");

            bindingA.close();
            assertEquals(1, bean.id(), "the imperative request is visible again");
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("get() re-checks the active flag after taking the lock")
    void getRechecksActiveAfterLock() throws InterruptedException {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);

        requestContext.activate();
        try {
            var captured = requestContext.capture();
            assertEquals(1, bean.id(), "the instance exists");

            RequestContext.RequestContextState state = captured.state;
            var exception = new AtomicReference<Throwable>();
            var thread = Thread.ofVirtual().unstarted(() -> {
                try (var binding = requestContext.bind(captured)) {
                    bean.id();
                } catch (Throwable t) {
                    exception.set(t);
                }
            });
            state.lock.lock();
            try {
                thread.start();

                long deadline = System.nanoTime() + 5_000_000_000L;
                while (!state.lock.hasQueuedThread(thread)) {
                    if (System.nanoTime() > deadline) {
                        fail("the get thread never queued on the state lock");
                    }
                    Thread.yield();
                }

                state.active = false;
            } finally {
                state.lock.unlock();
            }

            thread.join();
            assertInstanceOf(ContextNotActiveException.class, exception.get(),
                    "get() failed after the request ended while waiting for the lock");
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("close() restores the previous frame even when endState throws")
    void closingRestoresThePreviousFrameWhenEndStateThrows() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);
        requestContext.activate();
        try {
            assertEquals(1, bean.id());

            var binding = requestContext.bind(RequestContext.Captured.NONE);
            requestContext.activate();
            assertEquals(2, bean.id(), "the frame owns a new request");

            requestContext.lifecycleEvents(qualifier -> {
                if (qualifier instanceof BeforeDestroyed) {
                    throw new RuntimeException("boom");
                }
            });

            assertThrows(RuntimeException.class, binding::close, "the endState exception propagates");

            requestContext.lifecycleEvents(null);
            assertTrue(requestContext.isActive(), "the previous frame is restored");
            assertEquals(1, bean.id(), "the previous request is visible again");
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("deactivate() with a throwing observer does not revive the ended state")
    void deactivateWithThrowingObserverDoesNotReviveTheEndedState() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);
        requestContext.activate();
        try {
            var captured = requestContext.capture();
            assertEquals(1, bean.id());

            requestContext.lifecycleEvents(qualifier -> {
                if (qualifier instanceof BeforeDestroyed) {
                    throw new RuntimeException("boom");
                }
            });

            assertThrows(RuntimeException.class, requestContext::deactivate);

            requestContext.lifecycleEvents(null);
            requestContext.activate();
            assertEquals(2, bean.id(), "a new request has a new instance");

            try (var binding = requestContext.bind(captured)) {
                assertThrows(ContextNotActiveException.class, bean::id,
                        "the earlier capture still sees the ended request");
            }
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("close() inside a runInScope opened within the binding is rejected")
    void closingInsideAScopeOpenedWithinTheBindingIsRejected() {
        var requestContext = container.requestContext();
        var bean = container.select(RequestBean.class);
        requestContext.activate();
        try {
            var captured = requestContext.capture();
            var binding = requestContext.bind(captured);
            assertEquals(1, bean.id());

            requestContext.runInScope(() -> {
                assertEquals(2, bean.id(), "the scope request takes over");
                assertThrows(IllegalStateException.class, binding::close,
                        "close() inside a runInScope opened within the binding is rejected");
            });

            assertEquals(1, bean.id(), "the binding is still in place");
            binding.close();
        } finally {
            requestContext.deactivate();
        }
    }
}
