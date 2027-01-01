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

import io.vidocq.jakartaee.cassini.internal.gen.AdapterRegistry;
import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import io.vidocq.jakartaee.cassini.spi.http.CassiniStack;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Jakarta REST 4.0 §9.1: an object that concurrent requests share answers for the request being processed when one of
 * its {@code @Context} fields is read. Objects a sub-resource locator returns may be shared (a locator that returns a
 * cached instance or {@code this}), and so may a {@code ContainerRequestContext} field of a shared resource: Cassini
 * wrote the values of the request that ran the injection into their fields, and a request that ran between the
 * injection and the read gave its own headers, security context or request context to another. The interleaving is
 * forced, so the tests are deterministic: request alice waits inside the method until request bob has run through it.
 */
class SharedLocatedObjectsTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    /** Alice's request stops in a method until bob's has run; bob's passes straight through. */
    private static final class Gate {
        final CountDownLatch aliceIn = new CountDownLatch(1);
        final CountDownLatch bobDone = new CountDownLatch(1);

        String answer(String user, java.util.function.Supplier<String> read) {
            if ("alice".equals(user)) {
                aliceIn.countDown();
                try {
                    bobDone.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            return read.get();
        }
    }

    private static final Gate TYPED = new Gate();
    private static final Gate DYNAMIC = new Gate();
    private static final Gate REQUEST_CONTEXT = new Gate();

    /** What a locator returns, shared by every request: a cached sub-resource. */
    public static class TypedSub {
        @Context
        HttpHeaders headers;

        @GET
        @Path("me")
        public String me() {
            return TYPED.answer(headers.getHeaderString("X-User"), () -> headers.getHeaderString("X-User"));
        }

        @Context
        SecurityContext security;

        @GET
        @Path("caller")
        public String caller() {
            Principal principal = security.getUserPrincipal();
            return principal == null ? "anonymous" : principal.getName();
        }
    }

    public static class DynamicSub {
        @Context
        HttpHeaders headers;

        @GET
        @Path("me")
        public String me() {
            return DYNAMIC.answer(headers.getHeaderString("X-User"), () -> headers.getHeaderString("X-User"));
        }
    }

    private static final TypedSub TYPED_SUB = new TypedSub();
    private static final DynamicSub DYNAMIC_SUB = new DynamicSub();

    @Path("located")
    public static class Root {
        @Path("typed")
        public TypedSub typed() {
            return TYPED_SUB;
        }

        @Path("dynamic")
        public Object dynamic() {
            return DYNAMIC_SUB;
        }
    }

    /** A shared resource with a request context field, which the specification does not list among the injectable types. */
    @Path("ctx")
    public static class ContextResource {
        @Context
        ContainerRequestContext request;

        @GET
        @Path("me")
        public String me() {
            return REQUEST_CONTEXT.answer(request.getHeaderString("X-User"), () -> request.getHeaderString("X-User"));
        }
    }

    /** A post-matching filter that says who the caller is, as an authentication filter does. */
    @Provider
    public static final class Authenticator implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            request.setSecurityContext(new SecurityContext() {
                @Override public Principal getUserPrincipal() { return () -> "filtered"; }
                @Override public boolean isUserInRole(String role) { return false; }
                @Override public boolean isSecure() { return false; }
                @Override public String getAuthenticationScheme() { return "TEST"; }
            });
        }
    }

    /** {@code Application.getSingletons()} is deprecated since Jakarta REST 4.0, yet the way to share a resource. */
    @SuppressWarnings("java:S1874")
    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(Root.class, Authenticator.class);
        }

        @Override
        public Set<Object> getSingletons() {
            return Set.of(new ContextResource());
        }
    }).build();

    private static InMemoryExchange send(InMemoryExchange exchange) {
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    private static void aliceAndBobRead(Gate gate, String path) throws Exception {
        var alice = new InMemoryExchange[1];
        Thread first = Thread.ofVirtual().start(
                () -> alice[0] = send(InMemoryExchange.get(path).header("X-User", "alice")));
        assertTrue(gate.aliceIn.await(5, TimeUnit.SECONDS), "alice's request never reached the method");

        InMemoryExchange bob = send(InMemoryExchange.get(path).header("X-User", "bob"));
        gate.bobDone.countDown();
        first.join(TimeUnit.SECONDS.toMillis(5));

        assertEquals("bob", bob.responseText());
        assertEquals("alice", alice[0].responseText(), "alice's request read bob's headers");
    }

    @Test
    void aRequestReadsItsOwnHeadersInATypedSubResourceThatRequestsShare() throws Exception {
        aliceAndBobRead(TYPED, "/located/typed/me");
    }

    @Test
    void aRequestReadsItsOwnHeadersInADynamicSubResourceThatRequestsShare() throws Exception {
        aliceAndBobRead(DYNAMIC, "/located/dynamic/me");
    }

    @Test
    void aRequestReadsItsOwnRequestContextInAResourceThatRequestsShare() throws Exception {
        aliceAndBobRead(REQUEST_CONTEXT, "/ctx/me");
    }

    /** What a post-matching filter set after the locators ran is what a field of the located object reads. */
    @Test
    void aLocatedObjectReadsTheSecurityContextThePostMatchingFiltersSet() {
        InMemoryExchange exchange = send(InMemoryExchange.get("/located/typed/caller"));
        assertEquals("filtered", exchange.responseText());
    }

    /** An object with a generated adapter is injected through it, and the adapter reads the shared request values. */
    @Test
    void aLocatedObjectWithAnAdapterIsInjectedThroughTheAdapter() {
        var bean = new BeanArg();
        new Invoker(type -> null).injectLocatedFields(bean, new MatchResult(null, java.util.Map.of()),
                InMemoryExchange.get("/located/typed/me?q=direct"));
        assertEquals("adapter", bean.q);
    }

    /** What a locator may return that the runtime cannot write an adapter for: a hidden class. */
    public static class Plain {
        @Context
        HttpHeaders headers;
    }

    /** An object no adapter can be made for is injected reflectively, with the same shared request values. */
    @Test
    void aLocatedObjectWithoutAnAdapterIsInjectedReflectively() throws Exception {
        byte[] bytes;
        try (var in = Plain.class.getResourceAsStream("SharedLocatedObjectsTest$Plain.class")) {
            bytes = in.readAllBytes();
        }
        Class<?> hidden = java.lang.invoke.MethodHandles.lookup().defineHiddenClass(bytes, true).lookupClass();
        Object located = hidden.getDeclaredConstructor().newInstance();
        assertTrue(AdapterRegistry.lookup(hidden).isEmpty(), "an adapter was made for the object");

        new Invoker(type -> null).injectLocatedFields(located, new MatchResult(null, java.util.Map.of()),
                InMemoryExchange.get("/located/typed/me").header("X-User", "carol"));

        var field = hidden.getDeclaredField("headers");
        field.setAccessible(true);
        var headers = (HttpHeaders) field.get(located);
        RequestScope.call(() -> {
            Invoker.publishCurrent(new MatchResult(null, java.util.Map.of()),
                    InMemoryExchange.get("/located/typed/me").header("X-User", "dave"));
            assertEquals("dave", headers.getHeaderString("X-User"),
                    "the field answers for the request being processed, not the one that injected it");
            return null;
        });
    }
}
