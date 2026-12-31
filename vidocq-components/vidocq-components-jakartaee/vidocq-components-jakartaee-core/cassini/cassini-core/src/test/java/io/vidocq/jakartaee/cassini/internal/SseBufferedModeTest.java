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
import io.vidocq.jakartaee.cassini.internal.sse.CassiniSse;
import io.vidocq.jakartaee.cassini.internal.sse.CassiniSseEventSink;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.RuntimeDelegate;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A transport that cannot stream gets an SSE sink that holds its events until it closes: the events it holds are
 * bounded, one past the bound fails the send and closes the sink, and a client that goes away closes it too, so that
 * the request ends. The events grew with every send of a broadcaster, and the request waited for the application
 * forever (vidocq-security-scans#139, scan finding {@code 20261203-F25}).
 */
class SseBufferedModeTest {

    private static final String PROPERTY = "io.vidocq.cassini.sse.maxBufferedSize";
    private static final Duration BOUND = Duration.ofSeconds(5);

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @AfterEach
    void clear() {
        System.clearProperty(PROPERTY);
    }

    @Path("/events")
    public static class Events {
        /** Sends one event and leaves the sink open, as a resource that hands it to a broadcaster does. */
        @GET @Produces(MediaType.SERVER_SENT_EVENTS)
        public void events(@Context SseEventSink sink, @Context Sse sse) {
            sink.send(sse.newEvent("hello"));
        }
    }

    @Test
    void theEventsHeldPastTheBoundFailTheSendAndCloseTheSink() throws Exception {
        System.setProperty(PROPERTY, "32");
        CassiniSse sse = new CassiniSse();
        var sink = new CassiniSseEventSink(new MessageBodyRegistry());

        sink.send(sse.newEvent("one")).toCompletableFuture().get(5, TimeUnit.SECONDS);
        sink.send(sse.newEvent("two")).toCompletableFuture().get(5, TimeUnit.SECONDS);
        var third = sink.send(sse.newEvent("three")).toCompletableFuture();

        ExecutionException failure = assertThrows(ExecutionException.class, () -> third.get(5, TimeUnit.SECONDS));
        assertInstanceOf(IOException.class, failure.getCause());
        assertTrue(sink.isClosed());
        assertEquals("data: one\n\ndata: two\n\n", new String(sink.toByteArray(), StandardCharsets.UTF_8));
        sink.awaitClose();
    }

    @Test
    void aClientThatGoesAwayEndsTheRequest() throws Exception {
        InMemoryExchange exchange = InMemoryExchange.get("/events");
        var stack = new CassiniStackBuilderImpl().application(new Application() {
            @Override
            public Set<Class<?>> getClasses() {
                return Set.of(Events.class);
            }
        }).build();
        Thread dispatch = Thread.ofVirtual().start(() -> stack.adapter().dispatch(exchange).toCompletableFuture().join());

        long deadline = System.nanoTime() + BOUND.toNanos();
        while (!exchange.watchesDisconnect()) {
            if (System.nanoTime() > deadline) fail("the dispatch never watched for the client to go away");
            LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
        exchange.disconnect();

        assertTrue(dispatch.join(BOUND), "the request ends once the client is gone");
        assertEquals(200, exchange.status());
        assertEquals("data: hello\n\n", exchange.responseText());
    }
}
