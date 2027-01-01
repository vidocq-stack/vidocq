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
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NameBinding;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * §3.6, §6.5.2, §6.5.5: the object that serves a root resource class may be of a subclass that carries the
 * annotations that secure it or bind filters to it: an instance the {@code Application} lists, served under the
 * {@code @Path} of its superclass. The routes were read on the superclass alone, so the subclass's security
 * annotation on a method it overrides, and its name binding, were ignored.
 */
class RootInstanceClassBindingTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface Secret {
    }

    @NameBinding
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface Audited {
    }

    /** Denies the methods that carry {@link Secret}, as a {@code @RolesAllowed} feature does. */
    @Provider
    public static final class SecretFeature implements DynamicFeature {
        @Override
        public void configure(ResourceInfo resourceInfo, FeatureContext context) {
            if (resourceInfo.getResourceMethod().isAnnotationPresent(Secret.class)) {
                context.register((ContainerRequestFilter) (ContainerRequestContext request) ->
                        request.abortWith(Response.status(403).build()));
            }
        }
    }

    @Provider
    @Audited
    public static final class AuditedResponseFilter implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().putSingle("X-Audited", "yes");
        }
    }

    @Path("users")
    public static class Users {
        @GET
        public String list() {
            return "users";
        }

        @DELETE
        @Path("{id}")
        public String delete() {
            return "deleted";
        }
    }

    /** What the application serves under the path of {@link Users}: the restricted variant. */
    public static class AdminUsers extends Users {
        @Override
        @Secret
        public String delete() {
            return "deleted by admin";
        }

        @Override
        @Audited
        public String list() {
            return "admin users";
        }
    }

    @SuppressWarnings("java:S1874") // Application.getSingletons() is deprecated, yet the way an application lists instances
    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(SecretFeature.class, AuditedResponseFilter.class);
        }

        @Override
        public Set<Object> getSingletons() {
            return Set.of(new AdminUsers());
        }
    }).build();

    private static InMemoryExchange send(InMemoryExchange exchange) {
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @Test
    void theSecurityAnnotationOfTheSubclassInstanceCounts() {
        var exchange = send(InMemoryExchange.request("DELETE", "/users/7", null, null));
        assertEquals(403, exchange.status(), exchange.responseText());
    }

    @Test
    void theNameBindingOfTheSubclassInstanceCounts() {
        var exchange = send(InMemoryExchange.get("/users"));
        assertEquals(200, exchange.status(), exchange.responseText());
        assertEquals("admin users", exchange.responseText());
        assertEquals("yes", exchange.responseHeader("X-Audited"));
    }
}
