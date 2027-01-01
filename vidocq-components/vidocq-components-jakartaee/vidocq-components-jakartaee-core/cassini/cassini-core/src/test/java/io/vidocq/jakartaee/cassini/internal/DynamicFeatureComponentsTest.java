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
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import jakarta.ws.rs.ext.WriterInterceptor;
import jakarta.ws.rs.ext.WriterInterceptorContext;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A component a {@code DynamicFeature} registers that is a {@code Feature} is configured for the method, and what it
 * registers is bound to it. The component was dropped without a word and the method marked configured, so the checks
 * a feature meant to install, a role check say, were missing from a method served as if it had them.
 */
class DynamicFeatureComponentsTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    /** Stands for a security check. */
    public static final class Deny implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.abortWith(Response.status(403).build());
        }
    }

    /** A feature that installs the check, as a security brick's feature does. */
    public static final class Guard implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            context.register(new Deny());
            return true;
        }
    }

    /** Registers the feature, for the methods of {@link Guarded}. */
    @Provider
    public static class RegistersAFeature implements DynamicFeature {
        @Override
        public void configure(ResourceInfo info, FeatureContext context) {
            if (info.getResourceClass() == Guarded.class) context.register(Guard.class);
            if (info.getResourceClass() == Broken.class) context.register(Exploding.class);
            if (info.getResourceClass() == Mixed.class) context.register(Mixing.class);
        }
    }

    /** A feature that fails when it is configured for a method. */
    public static final class Exploding implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            throw new IllegalArgumentException("no configuration");
        }
    }

    /** Stands for an interceptor on the entity a writer writes. */
    public static final class Stamping implements WriterInterceptor {
        @Override
        public void aroundWriteTo(WriterInterceptorContext context) throws IOException {
            context.getHeaders().putSingle("X-Stamped", "yes");
            context.proceed();
        }
    }

    /** Stands for an interceptor on the entity a reader reads. */
    public static final class Reading implements ReaderInterceptor {
        @Override
        public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
            return context.proceed();
        }
    }

    /** A component that is neither a filter, an interceptor nor a feature: it has no method to bind to. */
    public static final class Mapping implements ExceptionMapper<IllegalStateException> {
        @Override
        public Response toResponse(IllegalStateException exception) {
            return Response.status(409).build();
        }
    }

    /** Registers interceptors, and a component that cannot be bound. */
    public static final class Mixing implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            context.register(new Stamping()).register(new Reading()).register(new Mapping());
            return true;
        }
    }

    @Path("/broken")
    public static class Broken {
        @GET public String get() { return "broken"; }
    }

    @Path("/mixed")
    public static class Mixed {
        @GET public String get() { return "mixed"; }
    }

    @Path("/guarded")
    public static class Guarded {
        @GET public String get() { return "guarded"; }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Guarded.class, RegistersAFeature.class);
        }
    }).build();

    @Test
    void aFeatureADynamicFeatureRegistersInstallsItsComponentsOnTheMethod() {
        InMemoryExchange exchange = InMemoryExchange.get("/guarded");
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();

        assertEquals(403, exchange.status(), exchange.responseText());
    }

    @Test
    void aFeatureThatFailsStopsTheMethodFromBeingServed() {
        var builder = new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(Broken.class, RegistersAFeature.class);
            }
        });

        var failure = assertThrows(IllegalStateException.class, builder::build);

        assertTrue(failure.getMessage().contains(Exploding.class.getName())
                && failure.getMessage().contains("Broken#get"), failure.getMessage());
        assertEquals("no configuration", failure.getCause().getMessage());
    }

    @Test
    void anInterceptorAFeatureRegistersIsBoundAndAComponentThatCannotBeBoundIsLogged() {
        try (LogCapture log = LogCapture.of(io.vidocq.jakartaee.cassini.internal.filter.FilterRegistry.class.getName())) {
            CassiniStack stack = new CassiniStackBuilderImpl().application(new Application() {
                @Override
                public Set<Class<?>> getClasses() {
                    return Set.of(Mixed.class, RegistersAFeature.class);
                }
            }).build();
            InMemoryExchange exchange = InMemoryExchange.get("/mixed");
            stack.adapter().dispatch(exchange).toCompletableFuture().join();

            assertEquals(200, exchange.status(), exchange.responseText());
            assertEquals("yes", exchange.responseHeader("X-Stamped"), "the writer interceptor was not bound");
            var warnings = log.at(java.util.logging.Level.WARNING);
            assertEquals(1, warnings.size(), warnings::toString);
            assertTrue(warnings.get(0).getMessage().contains(Mapping.class.getName())
                    && warnings.get(0).getMessage().contains("not applied to the method"), warnings.get(0).getMessage());
        }
    }
}
