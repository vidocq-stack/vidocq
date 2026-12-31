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
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Jakarta REST 4.0 §3.1.1, §9.1: a resource that lives longer than one request (an {@code Application.getSingletons()}
 * instance here) is shared by concurrent requests. Cassini wrote each request's {@code @Context} values and
 * {@code @*Param} values into its fields: a request read another user's headers, or the parameter of a previous request
 * it did not send (scan findings {@code 20261203-F10} and {@code F16} of vidocq-security-scans). The {@code Application}
 * is shared the same way (§9.2.1). The interleaving is forced, so the tests are deterministic.
 */
class SharedResourceFieldsTest {

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    private static final CountDownLatch ALICE_IN_METHOD = new CountDownLatch(1);
    private static final CountDownLatch BOB_DONE = new CountDownLatch(1);
    private static final CountDownLatch ALICE_IN_APPLICATION = new CountDownLatch(1);
    private static final CountDownLatch BOB_DONE_WITH_APPLICATION = new CountDownLatch(1);

    @Path("shared")
    public static class SharedResource {
        @Context
        HttpHeaders headers;

        @QueryParam("who")
        String who;

        /** Answers the caller's X-User header; alice's request waits until bob's has run. */
        @GET
        @Path("me")
        public String me() {
            if ("alice".equals(headers.getHeaderString("X-User"))) {
                ALICE_IN_METHOD.countDown();
                await(BOB_DONE);
            }
            return headers.getHeaderString("X-User");
        }

        @GET
        @Path("who")
        public String who() {
            return String.valueOf(who);
        }

        /** Answers the caller's X-User header as the application reads it; alice's request waits for bob's. */
        @GET
        @Path("app")
        public String app(@Context Application application) {
            var shared = (SharedApplication) application;
            if ("alice".equals(shared.headers.getHeaderString("X-User"))) {
                ALICE_IN_APPLICATION.countDown();
                await(BOB_DONE_WITH_APPLICATION);
            }
            return shared.headers.getHeaderString("X-User");
        }

        private static void await(CountDownLatch latch) {
            try {
                latch.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public static class SharedApplication extends Application {
        @Context
        HttpHeaders headers;

        @QueryParam("who")
        String who;

        /** Deprecated since Jakarta REST 4.0, yet still supported: the way to share a resource this test exercises. */
        @Override
        @SuppressWarnings("java:S1874")
        public Set<Object> getSingletons() {
            return Set.of(new SharedResource());
        }
    }

    private static final SharedApplication APPLICATION = new SharedApplication();

    private static final CassiniStack STACK = new CassiniStackBuilderImpl().application(APPLICATION).build();

    private static InMemoryExchange send(InMemoryExchange exchange) {
        STACK.adapter().dispatch(exchange).toCompletableFuture().join();
        return exchange;
    }

    @Test
    void aRequestReadsItsOwnHeadersInASharedResourceWhileAnotherRuns() throws Exception {
        var alice = new InMemoryExchange[1];
        Thread first = Thread.ofVirtual().start(
                () -> alice[0] = send(InMemoryExchange.get("/shared/me").header("X-User", "alice")));
        assertTrue(ALICE_IN_METHOD.await(5, TimeUnit.SECONDS), "alice's request never reached the method");

        InMemoryExchange bob = send(InMemoryExchange.get("/shared/me").header("X-User", "bob"));
        BOB_DONE.countDown();
        first.join(TimeUnit.SECONDS.toMillis(5));

        assertEquals("bob", bob.responseText());
        assertEquals("alice", alice[0].responseText(), "alice's request read bob's headers");
    }

    @Test
    void aRequestReadsItsOwnHeadersInTheApplicationWhileAnotherRuns() throws Exception {
        var alice = new InMemoryExchange[1];
        Thread first = Thread.ofVirtual().start(
                () -> alice[0] = send(InMemoryExchange.get("/shared/app").header("X-User", "alice")));
        assertTrue(ALICE_IN_APPLICATION.await(5, TimeUnit.SECONDS), "alice's request never reached the method");

        InMemoryExchange bob = send(InMemoryExchange.get("/shared/app").header("X-User", "bob"));
        BOB_DONE_WITH_APPLICATION.countDown();
        first.join(TimeUnit.SECONDS.toMillis(5));

        assertEquals("bob", bob.responseText());
        assertEquals("alice", alice[0].responseText(), "alice's request read bob's headers");
    }

    @Test
    void theApplicationNeverGetsTheParameterOfARequest() {
        send(InMemoryExchange.get("/shared/app?who=carol").header("X-User", "carol"));
        assertNull(APPLICATION.who, "the application read the parameter of a request");
    }

    /** §3.2: the fields Cassini leaves alone in a shared resource, which it warns about when the stack is built. */
    @Test
    void theParameterFieldsOfASharedResourceAreKnown() {
        assertEquals(List.of("SharedResource.who"), InjectableFields.paramFields(SharedResource.class));
        assertEquals(List.of("SharedApplication.who"), InjectableFields.paramFields(SharedApplication.class));
    }

    @Test
    void aRequestNeverReadsTheParameterOfAPreviousRequestInASharedResource() {
        send(InMemoryExchange.get("/shared/who?who=alice"));
        InMemoryExchange bob = send(InMemoryExchange.get("/shared/who"));
        assertEquals(200, bob.status(), bob::responseText);
        assertNotEquals("alice", bob.responseText(), "bob's request read the parameter alice sent");
    }
}
