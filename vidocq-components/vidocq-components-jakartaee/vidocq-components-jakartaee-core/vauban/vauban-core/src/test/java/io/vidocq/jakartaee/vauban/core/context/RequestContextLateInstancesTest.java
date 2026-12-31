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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.core.container.VaubanContainer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A request-scoped instance created while the request context is being destroyed, typically a
 * bean first used in the {@code @PreDestroy} of another request bean, is destroyed with the
 * request too (Vidocq/vidocq#919, BUG-20261214-17).
 */
@DisplayName("RequestContext: instances created while the request is destroyed")
class RequestContextLateInstancesTest {

    @RequestScoped
    public static class Late {
        static final AtomicInteger created = new AtomicInteger();
        static final AtomicInteger destroyed = new AtomicInteger();

        @PostConstruct
        void start() {
            created.incrementAndGet();
        }

        public void use() {
            // only resolves the instance
        }

        @PreDestroy
        void end() {
            destroyed.incrementAndGet();
        }
    }

    @RequestScoped
    public static class Farewell {
        @Inject
        Late late;

        public void touch() {
            // only resolves the instance
        }

        @PreDestroy
        void leave() {
            late.use();
        }
    }

    /** With {@link Pong}, a pair that recreates each other forever: deactivation must still end. */
    @RequestScoped
    public static class Ping {
        static final AtomicInteger destroyed = new AtomicInteger();

        @Inject
        Pong pong;

        public void touch() {
            // only resolves the instance
        }

        @PreDestroy
        void end() {
            destroyed.incrementAndGet();
            pong.touch();
        }
    }

    @RequestScoped
    public static class Pong {
        static final AtomicInteger destroyed = new AtomicInteger();

        @Inject
        Ping ping;

        public void touch() {
            // only resolves the instance
        }

        @PreDestroy
        void end() {
            destroyed.incrementAndGet();
            ping.touch();
        }
    }

    private VaubanContainer container;

    @BeforeEach
    void start() {
        Late.created.set(0);
        Late.destroyed.set(0);
        Ping.destroyed.set(0);
        Pong.destroyed.set(0);
        container = VaubanContainer.builder()
                .addBeanClass(Late.class)
                .addBeanClass(Farewell.class)
                .addBeanClass(Ping.class)
                .addBeanClass(Pong.class)
                .build();
    }

    @AfterEach
    void stop() {
        container.close();
    }

    @Test
    @DisplayName("a bean first used in a @PreDestroy of a scoped request is destroyed with it")
    void firstUsedInPreDestroyOfScopedRequest() {
        var farewell = container.select(Farewell.class);
        container.requestContext().runInScope(farewell::touch);
        assertEquals(1, Late.created.get(), "the late bean is created in the @PreDestroy");
        assertEquals(1, Late.destroyed.get(), "and destroyed with the request");
    }

    @Test
    @DisplayName("a bean first used in a @PreDestroy of an imperative activation is destroyed with it")
    void firstUsedInPreDestroyOfImperativeActivation() {
        var farewell = container.select(Farewell.class);
        var requestContext = container.requestContext();
        requestContext.activate();
        try {
            farewell.touch();
        } finally {
            requestContext.deactivate();
        }
        assertEquals(1, Late.created.get(), "the late bean is created in the @PreDestroy");
        assertEquals(1, Late.destroyed.get(), "and destroyed with the request");
        assertFalse(requestContext.isActive(), "the context is no longer active");
    }

    @Test
    @DisplayName("a bean used during the request and again in a @PreDestroy is destroyed as often as created")
    void usedDuringTheRequestAndInPreDestroy() {
        var farewell = container.select(Farewell.class);
        var late = container.select(Late.class);
        container.requestContext().runInScope(() -> {
            farewell.touch();
            late.use();
        });
        assertTrue(Late.created.get() >= 1, "the late bean is created");
        assertEquals(Late.created.get(), Late.destroyed.get(), "every instance created is destroyed");
    }

    @Test
    @DisplayName("two beans that recreate each other in their @PreDestroy do not keep the request alive")
    void beansRecreatingEachOtherEnd() {
        var ping = container.select(Ping.class);
        var requestContext = container.requestContext();
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> requestContext.runInScope(ping::touch));
        assertTrue(Ping.destroyed.get() >= 1, "the first instance is destroyed");
        assertTrue(Pong.destroyed.get() >= 1, "the instance its @PreDestroy created is destroyed too");
    }
}
