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

import io.vidocq.jakartaee.vauban.api.ProxyLink;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.UnproxyableResolutionException;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A normal-scoped bean whose constructors are all private is proxyable once the {@code (ProxyLink)} entry constructor
 * is on its class (woven by the javac plugin, the Maven plugin or the load-time agent, or written by hand): the proxy
 * chains to that constructor, as for a bean with a parameterized constructor only (Vidocq/vauban#24). Without it, the
 * bean stays unproxyable, as CDI 4.1 section 3.10 and the TCK require (#694).
 */
@DisplayName("A normal-scoped bean with private constructors only")
class PrivateConstructorNormalScopedTest {

    /** What the weavers produce from a bean with a private no-arg constructor. */
    @ApplicationScoped
    public static class Woven {
        static final AtomicInteger CONSTRUCTIONS = new AtomicInteger();

        private Woven() {
            CONSTRUCTIONS.incrementAndGet();
        }

        protected Woven(ProxyLink link) {
            // client-proxy entry point, no side effect
        }

        public String hello() {
            return "hello";
        }
    }

    /** What the weavers produce from a bean with a private {@code @Inject} constructor. */
    @ApplicationScoped
    public static class WovenInject {
        private final Collaborator collaborator;

        @Inject
        private WovenInject(Collaborator collaborator) {
            this.collaborator = collaborator;
        }

        @SuppressWarnings("java:S1172") // the parameter is the signature under test
        protected WovenInject(ProxyLink link) {
            this.collaborator = null;
        }

        public String name() {
            return collaborator.name();
        }
    }

    /** A bean with private constructors and a private no-arg one next to the entry constructor of the other shape. */
    @jakarta.enterprise.context.Dependent
    public static class Collaborator {
        public String name() {
            return "collaborator";
        }
    }

    /** The bean the weavers have not touched: private no-arg constructor only. */
    @ApplicationScoped
    public static class Unwoven {
        private Unwoven() {
        }

        public String hello() {
            return "hello";
        }
    }

    /** A private {@code (ProxyLink)} constructor is no entry point: the proxy could not call it. */
    @ApplicationScoped
    public static class PrivateEntry {
        private PrivateEntry() {
        }

        // Never called and its parameter never read, on purpose: the container only inspects this private
        // (ProxyLink) signature, and the test expects it to be refused as an entry point.
        @SuppressWarnings({"java:S1172", "UnusedMethod", "UnusedVariable"})
        private PrivateEntry(ProxyLink link) {
            // not an entry point: the proxy cannot call a private constructor
        }

        public String hello() {
            return "hello";
        }
    }

    @Test
    @DisplayName("a (ProxyLink) constructor makes it proxyable, and the business constructor runs once")
    void wovenIsProxyable() {
        Woven.CONSTRUCTIONS.set(0);
        try (var container = VaubanContainer.builder().addBeanClass(Woven.class).build()) {
            var bean = container.select(Woven.class);
            assertEquals(0, Woven.CONSTRUCTIONS.get(), "the proxy must not run the business constructor");
            assertEquals("hello", bean.hello());
            assertEquals(1, Woven.CONSTRUCTIONS.get(), "the contextual instance is built once, by the container");
        }
    }

    @Test
    @DisplayName("a (ProxyLink) constructor makes a private @Inject constructor bean proxyable")
    void wovenInjectIsProxyable() {
        try (var container = VaubanContainer.builder().addBeanClass(WovenInject.class)
                .addBeanClass(Collaborator.class).build()) {
            assertEquals("collaborator", container.select(WovenInject.class).name());
        }
    }

    @Test
    @DisplayName("without it, it is still unproxyable")
    void unwovenIsUnproxyable() {
        try (var container = VaubanContainer.builder().addBeanClass(Unwoven.class).build()) {
            var failure = assertThrows(UnproxyableResolutionException.class, () -> container.select(Unwoven.class));
            assertTrue(failure.getMessage().contains("private no-arg constructor"), failure.getMessage());
        }
    }

    @Test
    @DisplayName("a private (ProxyLink) constructor does not count")
    void privateEntryDoesNotCount() {
        try (var container = VaubanContainer.builder().addBeanClass(PrivateEntry.class).build()) {
            assertThrows(UnproxyableResolutionException.class, () -> container.select(PrivateEntry.class));
        }
    }
}
