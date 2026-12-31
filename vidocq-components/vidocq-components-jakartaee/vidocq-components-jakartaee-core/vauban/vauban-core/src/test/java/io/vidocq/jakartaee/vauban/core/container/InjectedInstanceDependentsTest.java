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
package io.vidocq.jakartaee.vauban.core.container;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The {@code @Dependent} instances an injected {@code Instance} obtains are dependent objects of that
 * {@code Instance}, itself a dependent object of the bean it is injected into: they are destroyed with that
 * bean, once, unless the caller destroyed them first (CDI 4.1 §6.4.1, BUG-20261214-18).
 */
@DisplayName("Instance: the dependent instances an injected Instance obtains go with its holder")
class InjectedInstanceDependentsTest {

    @Dependent
    public static class Part {
        static final AtomicInteger created = new AtomicInteger();
        static final AtomicInteger destroyed = new AtomicInteger();

        @PostConstruct
        void start() {
            created.incrementAndGet();
        }

        @PreDestroy
        void end() {
            destroyed.incrementAndGet();
        }
    }

    /** Holds an {@code Instance} in a field, for the life of the application. */
    @ApplicationScoped
    public static class FieldHolder {
        @Inject
        Instance<Part> parts;

        public Part get() {
            return parts.get();
        }

        public void destroy(Part part) {
            parts.destroy(part);
        }

        public int iterate() {
            int count = 0;
            for (var _ : parts) {
                count++;
            }
            return count;
        }
    }

    /** Holds an {@code Instance} it received in its constructor. */
    @ApplicationScoped
    public static class ConstructorHolder {
        private final Instance<Part> parts;

        @Inject
        public ConstructorHolder(Instance<Part> parts) {
            this.parts = parts;
        }

        /** Without a no-argument constructor, a normal-scoped bean has no client proxy: CDI requires one. */
        protected ConstructorHolder() {
            this.parts = null;
        }

        public Part get() {
            return parts.get();
        }
    }

    /** Holds an {@code Instance} for one request. */
    @RequestScoped
    public static class RequestHolder {
        @Inject
        Instance<Part> parts;

        public Part get() {
            return parts.get();
        }
    }

    @BeforeEach
    void reset() {
        Part.created.set(0);
        Part.destroyed.set(0);
    }

    private static VaubanContainer container() {
        return VaubanContainer.builder()
                .addBeanClass(Part.class)
                .addBeanClass(FieldHolder.class)
                .addBeanClass(ConstructorHolder.class)
                .addBeanClass(RequestHolder.class)
                .build();
    }

    @Test
    @DisplayName("a field Instance: the parts the caller kept are destroyed when the holder goes")
    void fieldInstanceKeptParts() {
        try (var container = container()) {
            var holder = container.select(FieldHolder.class);
            for (int i = 0; i < 3; i++) {
                holder.get();
            }
            assertEquals(0, Part.destroyed.get(), "nothing is destroyed while the holder lives");
        }
        assertEquals(3, Part.created.get(), "three parts");
        assertEquals(3, Part.destroyed.get(), "all three destroyed with the holder");
    }

    @Test
    @DisplayName("a field Instance: a part the caller destroyed is not destroyed a second time")
    void fieldInstanceDestroyedPartsOnce() {
        try (var container = container()) {
            var holder = container.select(FieldHolder.class);
            holder.destroy(holder.get());
            holder.get();
            assertEquals(1, Part.destroyed.get(), "the caller destroyed one");
        }
        assertEquals(2, Part.created.get(), "two parts");
        assertEquals(2, Part.destroyed.get(), "each destroyed once");
    }

    @Test
    @DisplayName("a field Instance: the parts its iterator gives are destroyed when the holder goes")
    void fieldInstanceIteratedParts() {
        try (var container = container()) {
            var holder = container.select(FieldHolder.class);
            assertEquals(1, holder.iterate(), "one bean of type Part");
            assertEquals(1, holder.iterate(), "one bean of type Part");
        }
        assertEquals(2, Part.created.get(), "two parts");
        assertEquals(2, Part.destroyed.get(), "both destroyed with the holder");
    }

    @Test
    @DisplayName("a constructor Instance: the parts are destroyed when the holder goes")
    void constructorInstanceParts() {
        try (var container = container()) {
            var holder = container.select(ConstructorHolder.class);
            holder.get();
            holder.get();
            assertEquals(0, Part.destroyed.get(), "nothing is destroyed while the holder lives");
        }
        assertEquals(2, Part.created.get(), "two parts");
        assertEquals(2, Part.destroyed.get(), "both destroyed with the holder");
    }

    @Test
    @DisplayName("a request holder's Instance: the parts are destroyed at the end of each request")
    void requestHolderParts() {
        try (var container = container()) {
            var holder = container.select(RequestHolder.class);
            container.requestContext().runInScope(() -> {
                holder.get();
                holder.get();
            });
            assertEquals(2, Part.destroyed.get(), "the first request's parts are destroyed with it");
            container.requestContext().runInScope(holder::get);
            assertEquals(3, Part.destroyed.get(), "and the second request's");
        }
        assertEquals(3, Part.created.get(), "three parts");
        assertEquals(3, Part.destroyed.get(), "none left at shutdown");
    }
}
