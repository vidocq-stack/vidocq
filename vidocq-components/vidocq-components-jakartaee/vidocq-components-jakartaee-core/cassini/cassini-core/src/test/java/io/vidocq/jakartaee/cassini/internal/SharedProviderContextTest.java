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
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Jakarta REST 4.0 §9.1: a value injected into a field of a provider, which is a singleton, must resolve the request
 * being processed. Cassini wrote the objects of each request into the fields of the one filter instance: a request
 * that ran between the injection and the filter's read gave its own {@code ResourceInfo} to another (scan findings
 * {@code 20261203-F8} and {@code F9} of vidocq-security-scans). The interleaving is forced here, so the test is
 * deterministic: request A waits inside the filter until request B has run through it.
 */
class SharedProviderContextTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    private static final CountDownLatch A_IN_FILTER = new CountDownLatch(1);
    private static final CountDownLatch B_DONE = new CountDownLatch(1);
    private static final List<String> SEEN_BY_A = new CopyOnWriteArrayList<>();

    /** An authorization filter in the style the specification endorses: it reads the matched method from a field. */
    @Provider
    public static final class AdminGuard implements ContainerRequestFilter {
        @Context
        ResourceInfo resourceInfo;

        @Override
        public void filter(ContainerRequestContext request) {
            String before = resourceInfo.getResourceMethod().getName();
            if ("admin".equals(before)) {
                A_IN_FILTER.countDown();
                await(B_DONE);
                SEEN_BY_A.add(before);
                SEEN_BY_A.add(resourceInfo.getResourceMethod().getName());
            }
            if ("admin".equals(resourceInfo.getResourceMethod().getName())) {
                request.abortWith(Response.status(Response.Status.FORBIDDEN).build());
            }
        }

        private static void await(CountDownLatch latch) {
            try {
                latch.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Path("race")
    public static class RaceResource {
        @GET
        @Path("admin")
        public String admin() {
            return "admin";
        }

        @GET
        @Path("open")
        public String open() {
            return "open";
        }
    }

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(new Application() {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(RaceResource.class, AdminGuard.class);
        }
    }).build();

    private static InMemoryExchange get(String path) {
        InMemoryExchange exchange = InMemoryExchange.get(path);
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @Test
    void aRequestThatRunsDuringAnotherFilterDoesNotChangeWhatThatFilterSees() throws Exception {
        var a = new InMemoryExchange[1];
        Thread requestA = Thread.ofVirtual().start(() -> a[0] = get("/race/admin"));
        assertTrue(A_IN_FILTER.await(5, TimeUnit.SECONDS), "request A never reached the filter");

        InMemoryExchange b = get("/race/open");
        B_DONE.countDown();
        requestA.join(TimeUnit.SECONDS.toMillis(5));

        assertEquals(200, b.status(), b::responseText);
        assertEquals(List.of("admin", "admin"), List.copyOf(SEEN_BY_A),
                "request A's filter saw the method of request B");
        assertEquals(403, a[0].status(), "request A reached the admin method: " + a[0].responseText());
    }
}
