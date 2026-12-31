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
import io.vidocq.jakartaee.cassini.spi.bean.BeanProvider;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@link Application} that lists classes or singletons publishes those, and no other resource (Jakarta REST 4.0
 * §2.3.2): the resources a bean provider discovers are added only to an {@code Application} that lists nothing. The
 * {@code @Provider} beans it discovers are kept whatever the {@code Application} lists: the platform's extensions
 * register their filters so, the security ones included. Up to 0.5.0, every {@code @Path} bean was served by every
 * {@code Application}, so a resource an application restricted to one answered under the path of another
 * (vidocq-security-scans#126, scan finding {@code 20261203-F19}).
 */
class ApplicationBeanResourcesTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Path("/listed")
    public static class Listed {
        @GET public String get() { return "listed"; }
    }

    @Path("/other")
    public static class Other {
        @GET public String get() { return "other"; }
    }

    /** A filter an extension registers as a bean, a security check say. */
    @Provider
    public static class Guard implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            if (request.getHeaderString("X-Pass") == null) request.abortWith(Response.status(401).build());
        }
    }

    /** Discovers both resources and the filter, as a CDI container does. */
    static final class Beans implements BeanProvider {
        @Override
        @SuppressWarnings("unchecked")
        public <T> T getBean(Class<T> type) {
            if (type == Listed.class) return (T) new Listed();
            if (type == Other.class) return (T) new Other();
            if (type == Guard.class) return (T) new Guard();
            throw new IllegalArgumentException("Not managed: " + type);
        }

        @Override
        public Set<Class<?>> getResourceClasses() {
            return new LinkedHashSet<>(List.of(Listed.class, Other.class, Guard.class));
        }
    }

    @Test
    void aResourceTheApplicationDoesNotListIsNotServed() {
        Application listing = new Application() {
            @Override public Set<Class<?>> getClasses() { return Set.of(Listed.class); }
        };

        assertEquals(200, dispatch(listing, "/listed").status());
        assertEquals(404, dispatch(listing, "/other").status());
    }

    @Test
    void aSingletonListsItsClassAlone() {
        Application singletons = new Application() {
            // getSingletons is deprecated, and still the way an Application lists an instance (§2.3.2)
            @SuppressWarnings("java:S1874")
            @Override public Set<Object> getSingletons() { return Set.of(new Listed()); }
        };

        assertEquals(200, dispatch(singletons, "/listed").status());
        assertEquals(404, dispatch(singletons, "/other").status());
    }

    @Test
    void theProvidersOfTheBeanProviderStayWhenTheApplicationLists() {
        Application listing = new Application() {
            @Override public Set<Class<?>> getClasses() { return Set.of(Listed.class); }
        };

        assertEquals(401, dispatch(listing, InMemoryExchange.get("/listed")).status(), "the guard still filters");
    }

    @Test
    void anApplicationThatListsNothingServesEveryResourceOfTheBeanProvider() {
        Application empty = new Application();

        assertEquals(200, dispatch(empty, "/listed").status());
        assertEquals(200, dispatch(empty, "/other").status());
        assertEquals(401, dispatch(empty, InMemoryExchange.get("/other")).status());
    }

    private static InMemoryExchange dispatch(Application application, String path) {
        return dispatch(application, InMemoryExchange.get(path).header("X-Pass", "yes"));
    }

    private static InMemoryExchange dispatch(Application application, InMemoryExchange exchange) {
        new CassiniStackBuilderImpl().application(application).beanProvider(new Beans()).build().adapter()
                .dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }
}
