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
import io.vidocq.jakartaee.cassini.spi.resource.ResourceFactory;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code ResourceFactory} decides the lifetime of what it creates, and Cassini is not told: a factory that hands out
 * one instance shares it between concurrent requests, which each wrote their own {@code @Context} values into its
 * fields (BUG-20261208-03 for the other kinds of shared resource). A factory that returns an instance it returned
 * already has a shared one: its {@code @Context} values resolve the request being processed from then on.
 */
class FactorySharedResourceTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    private static final CountDownLatch ALICE_IN_METHOD = new CountDownLatch(1);
    private static final CountDownLatch BOB_DONE = new CountDownLatch(1);

    @Path("factory")
    public static class Shared {
        @Context
        HttpHeaders headers;

        @GET
        @Path("me")
        public String me() {
            if ("alice".equals(headers.getHeaderString("X-User"))) {
                ALICE_IN_METHOD.countDown();
                try {
                    BOB_DONE.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            return headers.getHeaderString("X-User");
        }
    }

    private static final Shared ONE = new Shared();

    /** A factory that keeps one instance, as an application's own pool or singleton registry does. */
    private static final ResourceFactory FACTORY = new ResourceFactory() {
        @Override
        @SuppressWarnings("unchecked")
        public <T> T create(Class<T> resourceClass) {
            return (T) ONE;
        }
    };

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().resourceFactory(FACTORY)
            .application(new Application() {
                @Override
                public Set<Class<?>> getClasses() {
                    return Set.of(Shared.class);
                }
            }).build();

    private static InMemoryExchange send(InMemoryExchange exchange) {
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @Test
    void aRequestReadsItsOwnHeadersInAnInstanceTheFactoryKeeps() throws Exception {
        var alice = new InMemoryExchange[1];
        Thread first = Thread.ofVirtual().start(
                () -> alice[0] = send(InMemoryExchange.get("/factory/me").header("X-User", "alice")));
        assertTrue(ALICE_IN_METHOD.await(5, TimeUnit.SECONDS), "alice's request never reached the method");

        InMemoryExchange bob = send(InMemoryExchange.get("/factory/me").header("X-User", "bob"));
        BOB_DONE.countDown();
        first.join(TimeUnit.SECONDS.toMillis(5));

        assertEquals("bob", bob.responseText());
        assertEquals("alice", alice[0].responseText(), "alice's request read bob's headers");
    }
}
