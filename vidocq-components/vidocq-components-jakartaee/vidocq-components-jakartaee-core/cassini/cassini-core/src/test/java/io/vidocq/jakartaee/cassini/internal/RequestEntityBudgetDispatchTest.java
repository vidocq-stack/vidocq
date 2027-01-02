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
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cassini reads the entity of a request whole before a reader gets it, each request within its own bound, and nothing
 * counted the bytes across requests: the requests in flight held their number times the bound. The bytes are now
 * counted in a budget shared by the requests of the server and by address, given back when the request ends, and a
 * request that does not fit is answered {@code 503} (the server is full) or {@code 413} (its address holds its share).
 * An {@code InputStream} parameter is the stream of the transport, not a copy.
 */
class RequestEntityBudgetDispatchTest {

    private static volatile CountDownLatch release;
    private static final AtomicReference<CountDownLatch> HOLDING = new AtomicReference<>();
    private static final AtomicReference<InputStream> HANDED = new AtomicReference<>();
    private static final AtomicReference<Integer> AVAILABLE_AT_ENTRY = new AtomicReference<>();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @Path("/things")
    public static class ThingResource {
        @POST
        @Consumes("text/plain")
        public String echo(String body) {
            return String.valueOf(body.length());
        }

        @POST
        @Path("hold")
        @Consumes("text/plain")
        public String hold(String body) throws InterruptedException {
            HOLDING.get().countDown();
            release.await(20, TimeUnit.SECONDS);
            return String.valueOf(body.length());
        }

        @POST
        @Path("stream")
        @Consumes("application/octet-stream")
        public String stream(InputStream in) throws IOException {
            HANDED.set(in);
            AVAILABLE_AT_ENTRY.set(in.available());
            return String.valueOf(in.readAllBytes().length);
        }
    }

    private RequestEntityBudget previous;

    private void budget(long limit) {
        previous = RequestEntityBudget.replaceShared(new RequestEntityBudget(limit));
    }

    @AfterEach
    void restore() {
        if (release != null) release.countDown();
        RequestEntityBudget.replaceShared(previous);
    }

    private static CassiniStack stack() {
        return new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(ThingResource.class);
            }
        }).build();
    }

    private static String body(int bytes) {
        return "x".repeat(bytes);
    }

    private static InMemoryExchange post(String path, int bytes, String from) {
        InMemoryExchange exchange = InMemoryExchange.post(path, "text/plain", body(bytes));
        return from == null ? exchange : exchange.from(from);
    }

    /** Starts {@code count} requests that each hold {@code bytes} until {@link #release} opens, and waits for them. */
    private static void hold(CassiniStack stack, int count, int bytes, java.util.function.IntFunction<String> from)
            throws Exception {
        release = new CountDownLatch(1);
        HOLDING.set(new CountDownLatch(count));
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        for (int i = 0; i < count; i++) {
            InMemoryExchange exchange = post("/things/hold", bytes, from.apply(i));
            CompletableFuture.runAsync(() -> stack.adapter().dispatch(exchange).toCompletableFuture().join(), executor);
        }
        assertTrue(HOLDING.get().await(20, TimeUnit.SECONDS), "the requests reached the resource method");
    }

    @Test
    void aRequestThatDoesNotFitWhatTheServerHasLeftIsAnswered503WithARetryAfter() throws Exception {
        budget(400);
        CassiniStack stack = stack();
        hold(stack, 4, 100, i -> "10.0.0." + (i + 1));

        InMemoryExchange refused = post("/things", 10, "10.0.0.9");
        stack.adapter().dispatch(refused).toCompletableFuture().join();

        assertEquals(503, refused.status());
        assertNotNull(refused.responseHeader("Retry-After"));
    }

    @Test
    void aRequestThatDoesNotFitTheShareOfItsAddressIsAnswered413WhileTheServerHasRoom() {
        budget(400);
        CassiniStack stack = stack();

        InMemoryExchange refused = post("/things", 150, "10.0.0.1");
        stack.adapter().dispatch(refused).toCompletableFuture().join();
        InMemoryExchange otherAddress = post("/things", 100, "10.0.0.2");
        stack.adapter().dispatch(otherAddress).toCompletableFuture().join();

        assertEquals(413, refused.status());
        assertEquals(200, otherAddress.status(), "the share is the address's: others are not affected");
    }

    @Test
    void twoRequestsOfOneAddressShareItsShare() throws Exception {
        budget(400);
        CassiniStack stack = stack();
        hold(stack, 1, 60, _ -> "10.0.0.1");

        InMemoryExchange second = post("/things", 60, "10.0.0.1");
        stack.adapter().dispatch(second).toCompletableFuture().join();
        InMemoryExchange third = post("/things", 60, "10.0.0.2");
        stack.adapter().dispatch(third).toCompletableFuture().join();

        assertEquals(413, second.status());
        assertEquals(200, third.status());
    }

    @Test
    void whatARequestHeldIsGivenBackWhenItEnds() {
        budget(400);
        CassiniStack stack = stack();
        RequestEntityBudget shared = RequestEntityBudget.shared();
        InMemoryExchange served = post("/things", 80, "10.0.0.1");
        InMemoryExchange refused = post("/things", 150, "10.0.0.1");

        stack.adapter().dispatch(served).toCompletableFuture().join();
        stack.adapter().dispatch(refused).toCompletableFuture().join();

        assertEquals(200, served.status());
        assertEquals(413, refused.status());
        assertEquals(0, shared.held());
        assertEquals(0, shared.held(RequestEntityBudget.peerOf(served.remoteAddress())));
    }

    @Test
    void aBodyWithoutALengthOrPastAChunkIsCountedAsItIsRead() {
        budget(1L << 22);
        CassiniStack stack = stack();
        RequestEntityBudget shared = RequestEntityBudget.shared();
        InMemoryExchange chunked = post("/things", 200_000, "10.0.0.1").replaceHeader("Content-Length", null);
        InMemoryExchange sized = post("/things", 200_000, "10.0.0.1");

        stack.adapter().dispatch(chunked).toCompletableFuture().join();
        stack.adapter().dispatch(sized).toCompletableFuture().join();

        assertEquals("200000", chunked.responseText());
        assertEquals("200000", sized.responseText());
        assertEquals(0, shared.held());
    }

    @Test
    void aBodyPastAChunkThatDoesNotFitIsRefusedBeforeItIsKept() {
        budget(300_000);
        CassiniStack stack = stack();
        InMemoryExchange tooMuchForTheAddress = post("/things", 200_000, "10.0.0.1").replaceHeader("Content-Length", null);
        InMemoryExchange tooMuchForTheServer = post("/things", 400_000, null).replaceHeader("Content-Length", null);

        stack.adapter().dispatch(tooMuchForTheAddress).toCompletableFuture().join();
        stack.adapter().dispatch(tooMuchForTheServer).toCompletableFuture().join();

        assertEquals(413, tooMuchForTheAddress.status());
        assertEquals(503, tooMuchForTheServer.status());
        assertEquals(0, RequestEntityBudget.shared().held());
    }

    @Test
    void aBudgetOfZeroCountsNothing() {
        budget(0);
        CassiniStack stack = stack();
        InMemoryExchange exchange = post("/things", 200_000, "10.0.0.1");

        stack.adapter().dispatch(exchange).toCompletableFuture().join();

        assertEquals(200, exchange.status());
        assertEquals(0, RequestEntityBudget.shared().held());
    }

    @Test
    void anInputStreamParameterIsTheStreamOfTheTransportAndCountsNothing() {
        budget(1_000);
        CassiniStack stack = stack();
        InMemoryExchange exchange = InMemoryExchange.post("/things/stream", "application/octet-stream", body(5_000))
                .from("10.0.0.1").transportBoundsBody();
        HANDED.set(null);

        stack.adapter().dispatch(exchange).toCompletableFuture().join();

        assertEquals(200, exchange.status(), "5000 bytes are far past a budget of 1000: none of them is held");
        assertEquals("5000", exchange.responseText());
        assertNotNull(HANDED.get());
        assertEquals(0, RequestEntityBudget.shared().held());
    }

    @Test
    void theStreamOfATransportThatDoesNotBoundTheBodyIsBoundedAndNotRead() {
        budget(1_000);
        String property = System.getProperty(RequestBodies.MAX_ENTITY_SIZE);
        System.setProperty(RequestBodies.MAX_ENTITY_SIZE, "4000");
        try {
            CassiniStack stack = stack();
            InMemoryExchange fits = InMemoryExchange.post("/things/stream", "application/octet-stream", body(3_000));
            InMemoryExchange announced = InMemoryExchange.post("/things/stream", "application/octet-stream", body(5_000));
            InMemoryExchange unannounced = InMemoryExchange.post("/things/stream", "application/octet-stream", body(5_000))
                    .replaceHeader("Content-Length", null);

            stack.adapter().dispatch(fits).toCompletableFuture().join();
            stack.adapter().dispatch(announced).toCompletableFuture().join();
            stack.adapter().dispatch(unannounced).toCompletableFuture().join();

            assertEquals(200, fits.status());
            assertEquals(413, announced.status(), "the announced length is past the bound: refused at once");
            assertEquals(413, unannounced.status(), "the method reads the stream: the bound is met while it reads");
        } finally {
            if (property == null) System.clearProperty(RequestBodies.MAX_ENTITY_SIZE);
            else System.setProperty(RequestBodies.MAX_ENTITY_SIZE, property);
        }
    }

    @Test
    void theStreamIsHandedOverUnreadAndWithoutACopy() {
        budget(1_000);
        CassiniStack stack = stack();
        InMemoryExchange exchange = InMemoryExchange.post("/things/stream", "application/octet-stream", body(10))
                .transportBoundsBody();

        stack.adapter().dispatch(exchange).toCompletableFuture().join();

        assertTrue(exchange.handedOutBodies.stream().anyMatch(stream -> stream == HANDED.get()),
                "the transport's own stream, not a copy of its bytes");
        assertEquals(10, AVAILABLE_AT_ENTRY.get(), "nothing of it was read before the method");
    }
}
