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
package io.vidocq.jakartaee.cassini.internal;

import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code Application} that returns several singletons of providers that share an annotated ancestor registers each
 * of them. The singletons were kept by the class that carries {@code @Provider}, the ancestor, so that the last one
 * replaced the others and a filter the application listed, a security one perhaps, never ran.
 */
class ApplicationSingletonProvidersTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    /** A filter that puts its own mark on the response; its subclasses are the singletons. */
    @Provider
    public static class Marking implements ContainerResponseFilter {
        private final String header;

        public Marking(String header) {
            this.header = header;
        }

        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().putSingle(header, "yes");
        }
    }

    public static final class Audit extends Marking {
        public Audit() {
            super("X-Audit");
        }
    }

    public static final class Access extends Marking {
        public Access() {
            super("X-Access");
        }
    }

    @Path("hello")
    public static class Hello {
        @GET
        public String hello() {
            return "hello";
        }
    }

    @SuppressWarnings("java:S1874") // Application.getSingletons() is deprecated, yet the way an application lists instances
    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Hello.class);
        }

        @Override
        public Set<Object> getSingletons() {
            return new LinkedHashSet<>(java.util.List.of(new Audit(), new Access()));
        }
    }).build();

    @Test
    void everySingletonOfAProviderIsRegistered() {
        InMemoryExchange exchange = InMemoryExchange.get("/hello");
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();

        assertEquals(200, exchange.status(), exchange.responseText());
        assertEquals("yes", exchange.responseHeader("X-Audit"), "the first singleton was replaced");
        assertEquals("yes", exchange.responseHeader("X-Access"));
    }

    /** A resource whose subclasses are the singletons: only one of them can be served at the path. */
    @Path("who")
    public static class Who {
        private final String name;

        public Who(String name) {
            this.name = name;
        }

        @GET
        public String who() {
            return name;
        }
    }

    public static final class First extends Who {
        public First() {
            super("first");
        }
    }

    public static final class Second extends Who {
        public Second() {
            super("second");
        }
    }

    @Test
    void twoSingletonsOfAResourceLogAWarningAndTheLastOneIsServed() {
        try (LogCapture log = LogCapture.of(CassiniStackBuilderImpl.class.getName())) {
            @SuppressWarnings("java:S1874") // Application.getSingletons() is deprecated, yet the way an application lists instances
            CassiniStack stack = new CassiniStackBuilderImpl().application(new Application() {
                @Override
                public Set<Object> getSingletons() {
                    return new LinkedHashSet<>(java.util.List.of(new First(), new Second()));
                }
            }).build();

            InMemoryExchange exchange = InMemoryExchange.get("/who");
            stack.adapter().dispatch(exchange).toCompletableFuture().join();

            assertEquals("second", exchange.responseText());
            var warnings = log.at(java.util.logging.Level.WARNING);
            assertEquals(1, warnings.size(), warnings::toString);
            String message = warnings.get(0).getMessage();
            assertTrue(message.contains(First.class.getName()) && message.contains(Second.class.getName())
                    && message.contains("only the last one is served"), message);
        }
    }
}
