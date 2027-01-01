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
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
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
 * §3.6, §6.5.2, §6.5.5: the method that implements a resource method may carry the annotations that secure it, and it
 * is not always the method the compiler shows first: the typed override of a method that an interface declares with a
 * type variable stands behind a bridge method of the erased signature. The method that implements the route must be
 * the override. A public method that a non-public class declares, inherited by a public subclass, stands behind the
 * bridge the compiler makes too; it was found already, and stays covered.
 */
class BridgeImplementationBindingTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface Secret {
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

    /** A generic interface: the route is the method of its erased signature. */
    public interface Repo<T> {
        @POST
        @Path("save")
        @Consumes("text/plain")
        String save(T body);
    }

    public static class StringRepo implements Repo<String> {
        @Override
        @Secret
        public String save(String body) {
            return "saved";
        }
    }

    public interface Api {
        @GET
        @Path("secret")
        String secret();
    }

    /** Not public: its public subclass gets a bridge method for the method it inherits. */
    static class Base implements Api {
        @Override
        @Secret
        public String secret() {
            return "secret";
        }
    }

    public static class Impl extends Base {
    }

    @Path("loc")
    public static class Locators {
        @Path("generic")
        public Repo<String> generic() {
            return new StringRepo();
        }

        @Path("inherited")
        public Api inherited() {
            return new Impl();
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Locators.class, SecretFeature.class);
        }
    }).build();

    private static InMemoryExchange send(InMemoryExchange exchange) {
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @Test
    void theTypedOverrideOfAGenericMethodCarriesTheAnnotationsOfTheRoute() {
        var exchange = send(InMemoryExchange.post("/loc/generic/save", "text/plain", "x"));
        assertEquals(403, exchange.status(), exchange.responseText());
    }

    @Test
    void aMethodInheritedFromANonPublicClassCarriesTheAnnotationsOfTheRoute() {
        var exchange = send(InMemoryExchange.get("/loc/inherited/secret"));
        assertEquals(403, exchange.status(), exchange.responseText());
    }
}
