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
import jakarta.ws.rs.NameBinding;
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
 * BUG-20261205-100: what the class a sub-resource locator declares carries still counts when the locator returns a
 * subclass of it. The route of a typed locator was that class, so its class-level name bindings and the filters the
 * dynamic features registered for it at startup applied; the route on the returned object keeps them, with those of
 * every class between the two. An annotation that is not {@code @Inherited}, on a class or on the method it
 * implements, is never dropped.
 */
class LocatedDeclaredTypeBindingTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    /** A name-bound guard, as an authentication filter bound by {@code @Secured} is. Not {@code @Inherited}. */
    @NameBinding
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.METHOD})
    public @interface Guarded {
    }

    /** A class-level marker a dynamic feature reads on the resource class, as Cervantes reads class-level
     *  {@code @RolesAllowed}. Not {@code @Inherited}, as {@code @RolesAllowed} is not. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    public @interface AdminOnly {
    }

    @Provider
    @Guarded
    public static final class GuardFilter implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.abortWith(Response.status(401).build());
        }
    }

    /** Denies the methods of a class marked {@link AdminOnly}, as the class-level fallback of Cervantes does. */
    @Provider
    public static final class AdminOnlyFeature implements DynamicFeature {
        @Override
        public void configure(ResourceInfo resourceInfo, FeatureContext context) {
            if (resourceInfo.getResourceClass().isAnnotationPresent(AdminOnly.class)) {
                context.register(new DenyFilter());
            }
        }
    }

    public static final class DenyFilter implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.abortWith(Response.status(403).build());
        }
    }

    // --- 1. class-level name binding on the declared class, subclass without override ---

    @Guarded
    public static class GuardedOps {
        @GET
        @Path("x")
        public String x() {
            return "guarded ops ran";
        }
    }

    /** What an application returns: a subclass that adds nothing on x(). */
    public static class GuardedOpsImpl extends GuardedOps {
    }

    // --- 2. class-level marker read by a dynamic feature, JAX-RS annotations on an interface ---

    public interface Ops {
        @GET
        @Path("x")
        String x();
    }

    @AdminOnly
    public static class AdminOps implements Ops {
        @Override
        public String x() {
            return "admin ops ran";
        }
    }

    /** A subclass that overrides x() without annotations: what an unrecognised proxy subclass looks like. */
    public static class AdminOpsChild extends AdminOps {
        @Override
        public String x() {
            return "admin ops child ran";
        }
    }

    // --- 3. method-level name binding on the implementation the locator declares ---

    public static class GuardedMethodOps implements Ops {
        @Override
        @Guarded
        public String x() {
            return "guarded method ran";
        }
    }

    public static class GuardedMethodOpsChild extends GuardedMethodOps {
        @Override
        public String x() {
            return "guarded method child ran";
        }
    }

    // --- 4. class-level name binding on a class between the declared one and the returned one ---
    @Guarded
    public static class GuardedMiddle extends Plain {
    }

    public static class GuardedLeaf extends GuardedMiddle {
    }

    public static class Plain {
        @GET
        @Path("x")
        public String x() {
            return "plain ran";
        }
    }

    // --- 5. an application class named as a container's proxy keeps its own annotations ---
    /** Named as a Vauban client proxy, but written by the application: its class-level binding counts. */
    @Guarded
    @SuppressWarnings("java:S101")
    public static final class NamedLike_ClientProxy extends Plain {
    }

    @Path("rev")
    public static class Root {
        @Path("guarded-class")
        public GuardedOps guardedClass() {
            return new GuardedOpsImpl();
        }

        @Path("guarded-class-anon")
        public GuardedOps guardedClassAnonymous() {
            return new GuardedOps() { };
        }

        @Path("admin-class")
        public AdminOps adminClass() {
            return new AdminOpsChild();
        }

        @Path("guarded-method")
        public GuardedMethodOps guardedMethod() {
            return new GuardedMethodOpsChild();
        }

        @Path("guarded-middle")
        public Plain guardedMiddle() {
            return new GuardedLeaf();
        }

        @Path("named-like-proxy")
        public Plain namedLikeProxy() {
            return new NamedLike_ClientProxy();
        }

        /** Control: the declared class itself still binds. */
        @Path("guarded-class-same")
        public GuardedOps guardedClassSame() {
            return new GuardedOps();
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Root.class, GuardFilter.class, AdminOnlyFeature.class);
        }
    }).build();

    private static InMemoryExchange get(String path) {
        InMemoryExchange exchange = InMemoryExchange.get(path);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @Test
    void control_theDeclaredClassItselfIsGuarded() {
        var exchange = get("/rev/guarded-class-same/x");
        assertEquals(401, exchange.status(), exchange.responseText());
    }

    @Test
    void aClassLevelNameBindingOfTheDeclaredClassSurvivesASubclass() {
        var exchange = get("/rev/guarded-class/x");
        assertEquals(401, exchange.status(), exchange.responseText());
    }

    @Test
    void aClassLevelNameBindingOfTheDeclaredClassSurvivesAnAnonymousSubclass() {
        var exchange = get("/rev/guarded-class-anon/x");
        assertEquals(401, exchange.status(), exchange.responseText());
    }

    @Test
    void aClassLevelMarkerTheFeaturesReadOnTheDeclaredClassSurvivesAnOverridingSubclass() {
        var exchange = get("/rev/admin-class/x");
        assertEquals(403, exchange.status(), exchange.responseText());
    }

    @Test
    void aClassLevelNameBindingOfAClassBetweenTheDeclaredAndTheReturnedOneCounts() {
        var exchange = get("/rev/guarded-middle/x");
        assertEquals(401, exchange.status(), exchange.responseText());
    }

    @Test
    void anApplicationClassNamedAsAProxyKeepsItsOwnBindings() {
        var exchange = get("/rev/named-like-proxy/x");
        assertEquals(401, exchange.status(), exchange.responseText());
    }

    @Test
    void aMethodLevelNameBindingOfTheDeclaredImplementationSurvivesAnOverridingSubclass() {
        var exchange = get("/rev/guarded-method/x");
        assertEquals(401, exchange.status(), exchange.responseText());
    }
}
