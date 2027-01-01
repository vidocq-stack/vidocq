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
package io.vidocq.jakartaee.cassini.internal.sse;

import io.vidocq.jakartaee.cassini.internal.MessageBodyRegistry;
import io.vidocq.jakartaee.cassini.internal.runtime.CassiniRuntimeDelegate;
import jakarta.ws.rs.ext.RuntimeDelegate;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.SseBroadcaster;
import jakarta.ws.rs.sse.SseEventSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The broadcaster delivers to each subscriber on its own: a client that keeps its connection open and reads nothing
 * holds neither the thread that broadcasts nor the delivery to the other subscribers, and is dropped once it falls too
 * far behind or stays blocked too long (vidocq-security-scans#138, scan finding {@code 20261203-F15}).
 */
class SseBroadcastIsolationTest {

    private static final Duration BOUND = Duration.ofSeconds(5);
    private static final String QUEUE = "io.vidocq.cassini.sse.broadcastQueue";
    private static final String TIMEOUT = "io.vidocq.cassini.sse.broadcastTimeout";

    private final CassiniSse sse = new CassiniSse();
    private final List<StalledSink> stalled = new ArrayList<>();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    @AfterEach
    void releaseAndClearProperties() {
        stalled.forEach(StalledSink::release);
        System.clearProperty(QUEUE);
        System.clearProperty(TIMEOUT);
    }

    @Test
    void aSubscriberThatReadsNothingHoldsNeitherTheBroadcastNorTheOthers() {
        SseBroadcaster broadcaster = sse.newBroadcaster();
        broadcaster.register(stalledSink());
        var healthy = new CassiniSseEventSink(new MessageBodyRegistry());
        broadcaster.register(healthy);

        assertTimeoutPreemptively(BOUND, () -> {
            broadcaster.broadcast(sse.newEvent("one"));
            broadcaster.broadcast(sse.newEvent("two"));
        }, "broadcast waited for the subscriber that reads nothing");

        await(() -> text(healthy).equals("data: one\n\ndata: two\n\n"), "the healthy subscriber got both events");
    }

    @Test
    void aSubscriberBlockedLongerThanTheTimeoutIsReportedClosedAndDropped() {
        System.setProperty(TIMEOUT, "200");
        SseBroadcaster broadcaster = sse.newBroadcaster();
        List<SseEventSink> errors = new CopyOnWriteArrayList<>();
        List<Throwable> causes = new CopyOnWriteArrayList<>();
        List<SseEventSink> closes = new CopyOnWriteArrayList<>();
        broadcaster.onError((sink, cause) -> { errors.add(sink); causes.add(cause); });
        broadcaster.onClose(closes::add);
        StalledSink blocked = stalledSink();
        broadcaster.register(blocked);
        var healthy = new CassiniSseEventSink(new MessageBodyRegistry());
        broadcaster.register(healthy);

        assertTimeoutPreemptively(BOUND, () -> {
            var first = broadcaster.broadcast(sse.newEvent("one"));
            blocked.sending.await();
            pause(Duration.ofMillis(300));
            var second = broadcaster.broadcast(sse.newEvent("two"));
            first.toCompletableFuture().get();
            second.toCompletableFuture().get();
        });

        await(blocked::isClosed, "the blocked subscriber is closed");
        assertEquals(List.of(blocked), errors);
        assertInstanceOf(IOException.class, causes.get(0));
        assertTrue(causes.get(0).getMessage().contains("200 ms"), causes.get(0).getMessage());
        assertEquals(List.of(blocked), closes);
        assertEquals(1, blocked.sent.size(), "nothing more is sent to a dropped subscriber");
        assertEquals("data: one\n\ndata: two\n\n", text(healthy));
    }

    /**
     * The bound is kept by a timer, not by the next broadcast: the stage a broadcast returns completes within the
     * timeout of a subscriber that is blocked, though nothing is broadcast after it.
     */
    @Test
    void aBlockedSubscriberIsDroppedWithoutAnotherBroadcast() {
        System.setProperty(TIMEOUT, "200");
        SseBroadcaster broadcaster = sse.newBroadcaster();
        List<SseEventSink> closes = new CopyOnWriteArrayList<>();
        broadcaster.onClose(closes::add);
        StalledSink blocked = stalledSink();
        broadcaster.register(blocked);

        assertTimeoutPreemptively(BOUND, () -> {
            var only = broadcaster.broadcast(sse.newEvent("one"));
            blocked.sending.await();
            only.toCompletableFuture().get();
        }, "the stage of the broadcast waited for a subscriber blocked past the timeout");

        await(blocked::isClosed, "the blocked subscriber is closed");
        assertEquals(List.of(blocked), closes);
    }

    @Test
    void aSubscriberThatFallsTooFarBehindIsDropped() {
        System.setProperty(QUEUE, "2");
        SseBroadcaster broadcaster = sse.newBroadcaster();
        List<Throwable> causes = new CopyOnWriteArrayList<>();
        broadcaster.onError((_, cause) -> causes.add(cause));
        StalledSink blocked = stalledSink();
        broadcaster.register(blocked);
        var healthy = new CassiniSseEventSink(new MessageBodyRegistry());
        broadcaster.register(healthy);

        assertTimeoutPreemptively(BOUND, () -> {
            List<CompletionStage<?>> stages = new ArrayList<>();
            stages.add(broadcaster.broadcast(sse.newEvent("1")));
            blocked.sending.await();
            for (int i = 2; i <= 5; i++) {
                // The bound holds for every subscriber: the healthy one takes each event before the next comes, so
                // that a thread of its that starts late does not leave it 2 events behind too.
                String previous = "data: " + (i - 1) + "\n\n";
                await(() -> text(healthy).endsWith(previous), "the healthy subscriber took the event before");
                stages.add(broadcaster.broadcast(sse.newEvent(Integer.toString(i))));
            }
            for (var stage : stages) stage.toCompletableFuture().get();
        });

        await(blocked::isClosed, "the subscriber left behind is closed");
        assertEquals(1, causes.size());
        assertTrue(causes.get(0).getMessage().contains("2 events"), causes.get(0).getMessage());
        assertEquals("data: 1\n\ndata: 2\n\ndata: 3\n\ndata: 4\n\ndata: 5\n\n", text(healthy));
    }

    @Test
    void everySubscriberGetsTheEventsInTheOrderTheyWereBroadcast() throws Exception {
        SseBroadcaster broadcaster = sse.newBroadcaster();
        List<CassiniSseEventSink> sinks = List.of(new CassiniSseEventSink(new MessageBodyRegistry()),
                new CassiniSseEventSink(new MessageBodyRegistry()), new CassiniSseEventSink(new MessageBodyRegistry()));
        sinks.forEach(broadcaster::register);
        StringBuilder expected = new StringBuilder();
        List<CompletionStage<?>> stages = new ArrayList<>();

        for (int i = 0; i < 200; i++) {
            stages.add(broadcaster.broadcast(sse.newEvent("e" + i)));
            expected.append("data: e").append(i).append("\n\n");
        }
        for (var stage : stages) stage.toCompletableFuture().get(BOUND.toSeconds(), TimeUnit.SECONDS);

        for (var sink : sinks) assertEquals(expected.toString(), text(sink));
    }

    @Test
    void aSendThatFailsIsReported() throws Exception {
        SseBroadcaster broadcaster = sse.newBroadcaster();
        List<Throwable> causes = new CopyOnWriteArrayList<>();
        List<SseEventSink> closes = new CopyOnWriteArrayList<>();
        broadcaster.onError((_, cause) -> causes.add(cause));
        broadcaster.onClose(closes::add);
        var gone = new SseEventSink() {
            private volatile boolean closed;
            @Override public boolean isClosed() { return closed; }
            @Override public CompletionStage<?> send(OutboundSseEvent event) {
                closed = true;
                return CompletableFuture.failedFuture(new IOException("client gone"));
            }
            @Override public void close() { closed = true; }
        };
        broadcaster.register(gone);

        broadcaster.broadcast(sse.newEvent("one")).toCompletableFuture().get(BOUND.toSeconds(), TimeUnit.SECONDS);

        assertEquals(1, causes.size());
        assertEquals("client gone", causes.get(0).getMessage());
        assertEquals(List.of(gone), closes);
    }

    @Test
    void closingTheBroadcasterSendsWhatWasBroadcastBeforeClosingTheSinks() {
        SseBroadcaster broadcaster = sse.newBroadcaster();
        List<SseEventSink> closes = new CopyOnWriteArrayList<>();
        broadcaster.onClose(closes::add);
        var slow = new SlowSink();
        broadcaster.register(slow);

        for (int i = 0; i < 5; i++) broadcaster.broadcast(sse.newEvent("e" + i));
        broadcaster.close();

        assertTrue(slow.isClosed(), "the sink is closed when close returns");
        assertEquals(List.of("e0", "e1", "e2", "e3", "e4"), slow.sent);
        assertEquals(List.of(slow), closes);
    }

    @Test
    void closingTheBroadcasterWaitsNoLongerThanTheTimeoutForABlockedSubscriber() {
        System.setProperty(TIMEOUT, "200");
        SseBroadcaster broadcaster = sse.newBroadcaster();
        List<SseEventSink> closes = new CopyOnWriteArrayList<>();
        broadcaster.onClose(closes::add);
        StalledSink blocked = stalledSink();
        broadcaster.register(blocked);
        var healthy = new CassiniSseEventSink(new MessageBodyRegistry());
        broadcaster.register(healthy);

        assertTimeoutPreemptively(BOUND, () -> {
            broadcaster.broadcast(sse.newEvent("one"));
            blocked.sending.await();
            broadcaster.close();
        });

        assertTrue(healthy.isClosed());
        assertEquals("data: one\n\n", text(healthy));
        await(blocked::isClosed, "the blocked subscriber is closed");
        assertEquals(2, closes.size());
        assertTrue(closes.contains(blocked) && closes.contains(healthy), closes::toString);
    }

    private StalledSink stalledSink() {
        StalledSink sink = new StalledSink();
        stalled.add(sink);
        return sink;
    }

    private static String text(CassiniSseEventSink sink) {
        return new String(sink.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void await(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + BOUND.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("Not within " + BOUND + ": " + what);
            pause(Duration.ofMillis(10));
        }
    }

    private static void pause(Duration duration) {
        LockSupport.parkNanos(duration.toNanos());
    }

    /** A client that keeps its connection open and reads nothing: the transport write never returns. */
    private static final class StalledSink implements SseEventSink {
        final CountDownLatch sending = new CountDownLatch(1);
        final List<OutboundSseEvent> sent = new CopyOnWriteArrayList<>();
        private final CountDownLatch released = new CountDownLatch(1);
        private volatile boolean closed;

        @Override public boolean isClosed() { return closed; }

        @Override
        public CompletionStage<?> send(OutboundSseEvent event) {
            sent.add(event);
            sending.countDown();
            try {
                released.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override public void close() { closed = true; }

        void release() { released.countDown(); }
    }

    /** A client that reads, slowly. */
    private static final class SlowSink implements SseEventSink {
        final List<String> sent = new CopyOnWriteArrayList<>();
        private volatile boolean closed;

        @Override public boolean isClosed() { return closed; }

        @Override
        public CompletionStage<?> send(OutboundSseEvent event) {
            pause(Duration.ofMillis(20));
            sent.add((String) event.getData());
            return CompletableFuture.completedFuture(null);
        }

        @Override public void close() { closed = true; }
    }
}
