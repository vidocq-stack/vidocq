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
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import jakarta.ws.rs.ext.WriterInterceptor;
import jakarta.ws.rs.ext.WriterInterceptorContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A filter or an interceptor a {@code DynamicFeature} registers for a resource method is bound to that resource
 * method: its resource class and its Java method (Jakarta REST 4.0 §6.5.3). Bound by the Java method alone, two resource
 * classes that inherit the same method each ran the filters the features registered for the other
 * (vidocq-security-scans#181).
 */
class DynamicBindingPerClassTest {

    private static final String BOUND = "X-Bound";
    private static final String WRITTEN = "X-Written";

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    public abstract static class Base {
        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String get() {
            return "ok";
        }
    }

    @Path("first")
    public static class First extends Base {
    }

    @Path("second")
    public static class Second extends Base {
    }

    /** Adds the simple name of the resource class it was registered for. */
    public static final class Stamp implements ContainerResponseFilter {
        private final String tag;

        Stamp(String tag) {
            this.tag = tag;
        }

        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().add(BOUND, tag);
        }
    }

    /** As {@link Stamp}, while the entity is written. */
    public static final class WrittenStamp implements WriterInterceptor {
        private final String tag;

        WrittenStamp(String tag) {
            this.tag = tag;
        }

        @Override
        public void aroundWriteTo(WriterInterceptorContext context) throws IOException {
            context.getHeaders().add(WRITTEN, tag);
            context.proceed();
        }
    }

    /** Registers, for each resource method, the stamps of its resource class, as a feature reading class roles does. */
    @Provider
    public static final class ClassFeature implements DynamicFeature {
        @Override
        public void configure(ResourceInfo info, FeatureContext context) {
            String tag = info.getResourceClass().getSimpleName();
            context.register(new Stamp(tag));
            context.register(new WrittenStamp(tag));
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(First.class, Second.class, ClassFeature.class);
        }
    }).build();

    @ParameterizedTest
    @CsvSource({"/first, First", "/second, Second"})
    void aResourceClassRunsOnlyTheFiltersRegisteredForIt(String path, String tag) {
        InMemoryExchange exchange = InMemoryExchange.get(path);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        assertEquals(200, exchange.status());
        assertEquals(List.of(tag), exchange.responseHeaders().get(BOUND), "response filters");
        assertEquals(List.of(tag), exchange.responseHeaders().get(WRITTEN), "writer interceptors");
    }
}
