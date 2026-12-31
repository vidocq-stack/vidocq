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
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A {@code DynamicFeature} that denies a resource method, as a {@code @RolesAllowed} feature does, denies it on every
 * way a sub-resource locator leads to it: a typed locator, a locator returning an {@code Object} or a {@code Class},
 * locators one behind the other, the annotation read on an interface, a {@code HEAD} answered by the {@code GET}
 * method. Its open neighbour stays open. The features skip the route that stands for a locator returning
 * {@code Object}, which is no resource method, and run for the method it leads to at its first request
 * (vidocq-security-scans#102, settled by CASSINI-052 and BUG-20261205-100).
 */
class LocatorDynamicFeatureDenyTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    /** Marks a method only a dynamic feature protects. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface Secret { }

    /** Denies every method that carries {@link Secret}, read on the method the feature is given. */
    @Provider
    public static final class SecretFeature implements DynamicFeature {
        @Override
        public void configure(ResourceInfo info, FeatureContext context) {
            if (info.getResourceMethod().isAnnotationPresent(Secret.class)) context.register(new Deny());
        }
    }

    public static final class Deny implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.abortWith(Response.status(403).build());
        }
    }

    public static class Item {
        @GET @Path("secret") @Secret public String secret() { return "secret"; }

        @GET @Path("open") public String open() { return "open"; }
    }

    /** The annotation on the interface, the method on the class a locator returns. */
    public interface Guarded {
        @GET @Path("secret") @Secret String secret();
    }

    public static class GuardedItem implements Guarded {
        @Override public String secret() { return "secret"; }
    }

    /** A locator behind a locator. */
    public static class Middle {
        @Path("item") public Object item() { return new Item(); }
    }

    @Path("/typed")
    public static class Typed {
        @Path("item") public Item item() { return new Item(); }
    }

    @Path("/object")
    public static class Untyped {
        @Path("item") public Object item() { return new Item(); }

        @Path("class") public Object itemClass() { return Item.class; }

        @Path("middle") public Object middle() { return new Middle(); }

        @Path("guarded") public Object guarded() { return new GuardedItem(); }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Typed.class, Untyped.class, SecretFeature.class);
        }
    }).build();

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
        "GET, /typed/item/secret, 403", "GET, /typed/item/open, 200",
        "GET, /object/item/secret, 403", "GET, /object/item/open, 200",
        "GET, /object/class/secret, 403",
        "GET, /object/middle/item/secret, 403", "GET, /object/middle/item/open, 200",
        "GET, /object/guarded/secret, 403",
        "HEAD, /object/item/secret, 403", "HEAD, /typed/item/secret, 403"})
    void aDeniedMethodStaysDeniedWhateverTheLocatorThatLeadsToIt(String method, String path, int status) {
        for (int i = 0; i < 2; i++) {
            InMemoryExchange exchange = InMemoryExchange.request(method, path, null, null);
            STACK.adapter().dispatch(exchange).toCompletableFuture().join();
            assertEquals(status, exchange.status(), method + " " + path + ", request " + (i + 1));
        }
    }
}
