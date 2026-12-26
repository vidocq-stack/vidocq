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
package io.vidocq.vauban.core.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.vauban.core.container.VaubanContainer;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.RequestScoped;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Cross-thread propagation of the request context: a request captured on one thread can be
 * bound on another, which then sees the very same instances — the primitive Jakarta
 * Concurrency's {@code ThreadContextProvider} adapters need (huygens-cdi-vauban).
 * Before this API existed, {@link RequestContext#activate()} on another thread created a
 * fresh, empty request (vauban#147) and the instances could not be shared.
 */
@DisplayName("RequestContext cross-thread propagation")
class RequestContextPropagationTest {

    @RequestScoped
    public static class RequestScopeCounter {
        private final String id = UUID.randomUUID().toString();
        private int count;

        public int increment() {
            return ++count;
        }

        public String id() {
            return id;
        }
    }

    private VaubanContainer container;

    @BeforeEach
    void start() {
        container = VaubanContainer.builder()
                .addBeanClass(RequestScopeCounter.class)
                .build();
    }

    @AfterEach
    void stop() {
        container.close();
    }

    @Test
    @DisplayName("capture returns null when no request is active on the thread")
    void captureReturnsNullWhenInactive() {
        assertNull(container.requestContext().captureRequest());
    }

    @Test
    @DisplayName("a captured request binds on another thread and shares its instances")
    void capturedRequestSharesInstancesAcrossThreads() throws Exception {
        var requestContext = container.requestContext();
        requestContext.activate();
        try {
            container.select(RequestScopeCounter.class).increment();
            var idOnA = container.select(RequestScopeCounter.class).id();
            var captured = requestContext.captureRequest();
            assertNotNull(captured);

            var seenOnB = new AtomicReference<String>();
            var thread = Thread.ofVirtual().unstarted(() -> {
                var previous = requestContext.bindRequest(captured);
                try {
                    seenOnB.set(container.select(RequestScopeCounter.class).id());
                } finally {
                    requestContext.bindRequest(previous);
                }
            });
            thread.start();
            thread.join();

            assertEquals(idOnA, seenOnB.get(), "the other thread sees the very same request instance");
            assertEquals(idOnA, container.select(RequestScopeCounter.class).id(),
                    "the capturing thread keeps its own request untouched");
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("binding a capture returns the previous binding, and restoring it gives the thread its own request back")
    void bindRestoresThePreviousRequest() throws Exception {
        var requestContext = container.requestContext();
        requestContext.activate();
        try {
            container.select(RequestScopeCounter.class).increment();
            var idOnA = container.select(RequestScopeCounter.class).id();
            var captured = requestContext.captureRequest();

            var seenOnB = new AtomicReference<String>();
            var restoredOnB = new AtomicReference<String>();
            var thread = Thread.ofVirtual().unstarted(() -> {
                requestContext.activate();
                try {
                    container.select(RequestScopeCounter.class).increment();
                    var idOnB = container.select(RequestScopeCounter.class).id();
                    assertNotEquals(idOnA, idOnB, "each thread has its own request (vauban#147)");

                    var previous = requestContext.bindRequest(captured);
                    try {
                        seenOnB.set(container.select(RequestScopeCounter.class).id());
                    } finally {
                        requestContext.bindRequest(previous);
                    }
                    restoredOnB.set(container.select(RequestScopeCounter.class).id());
                    assertEquals(idOnB, restoredOnB.get(), "restoring gives the thread its own request back");
                } finally {
                    requestContext.deactivate();
                }
            });
            thread.start();
            thread.join();

            assertEquals(idOnA, seenOnB.get());
        } finally {
            requestContext.deactivate();
        }
    }

    @Test
    @DisplayName("binding null clears the thread's request")
    void bindNullClearsTheBinding() throws Exception {
        var requestContext = container.requestContext();
        requestContext.activate();
        try {
            container.select(RequestScopeCounter.class).increment();
            var captured = requestContext.captureRequest();

            var thrown = new AtomicReference<Throwable>();
            var thread = Thread.ofVirtual().unstarted(() -> {
                requestContext.bindRequest(captured);
                requestContext.bindRequest(null);
                try {
                    container.select(RequestScopeCounter.class).id();
                } catch (Throwable t) {
                    thrown.set(t);
                }
            });
            thread.start();
            thread.join();

            assertTrue(thrown.get() instanceof ContextNotActiveException,
                    "with the binding cleared, the request context is not active: " + thrown.get());
        } finally {
            requestContext.deactivate();
        }
    }
}
