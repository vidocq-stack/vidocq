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
import io.vidocq.jakartaee.cassini.spi.http.CassiniStreamingSink;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One event at a time reaches the transport of a sink: its write and its flush are not mixed with those of an event
 * another thread sends to the same sink (an application thread and a broadcaster, say). The streams of the JDK and
 * servlet transports are not thread-safe, and two sends interleaved their bytes and the chunk framing, so the client
 * dropped the stream (vidocq-security-scans#140, scan finding {@code 20261203-F35}).
 */
class SseConcurrentSendTest {

    private static final int EVENTS = 10;

    private final CassiniSse sse = new CassiniSse();

    @BeforeAll
    static void runtimeDelegate() {
        RuntimeDelegate.setInstance(new CassiniRuntimeDelegate());
    }

    /**
     * A transport stream that is no more thread-safe than the JDK's: it writes a chunk in two steps, and between them
     * waits a little for another writer, so that two concurrent writes mix for sure.
     */
    private static final class SlowStream implements CassiniStreamingSink {
        @SuppressWarnings("JdkObsolete") // concurrent writers mix on purpose: the buffer has to survive them to show it
        final StringBuffer wire = new StringBuffer();
        final AtomicInteger inside = new AtomicInteger();
        final AtomicInteger mostInside = new AtomicInteger();

        @Override
        public CompletionStage<Void> writeChunk(byte[] data) {
            String chunk = new String(data, StandardCharsets.UTF_8);
            mostInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
            wire.append(chunk, 0, chunk.length() / 2);
            long deadline = System.nanoTime() + Duration.ofMillis(20).toNanos();
            while (inside.get() < 2 && System.nanoTime() < deadline) LockSupport.parkNanos(100_000);
            wire.append(chunk.substring(chunk.length() / 2));
            inside.decrementAndGet();
            return CompletableFuture.completedFuture(null);
        }

        @Override public CompletionStage<Void> flush() { return CompletableFuture.completedFuture(null); }
        @Override public CompletionStage<Void> close() { return CompletableFuture.completedFuture(null); }
        @Override public boolean isOpen() { return true; }
    }

    @Test
    void twoThreadsSendingToOneSinkDoNotMixTheirEvents() throws Exception {
        var stream = new SlowStream();
        var sink = new CassiniSseEventSink(new MessageBodyRegistry(), stream);
        var start = new CountDownLatch(1);
        List<Thread> senders = new ArrayList<>();
        for (String text : List.of("from-the-application", "from-the-broadcaster")) {
            senders.add(Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    for (int i = 0; i < EVENTS; i++) {
                        sink.send(sse.newEvent(text)).toCompletableFuture().get(5, TimeUnit.SECONDS);
                    }
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
        }

        start.countDown();
        for (Thread sender : senders) assertTrue(sender.join(Duration.ofSeconds(10)), "the senders finish");

        assertEquals(1, stream.mostInside.get(), "one event at a time reaches the transport");
        String[] events = stream.wire.toString().split("\n\n", -1);
        assertEquals(2 * EVENTS + 1, events.length);
        for (int i = 0; i < 2 * EVENTS; i++) {
            assertTrue(events[i].equals("data: from-the-application") || events[i].equals("data: from-the-broadcaster"),
                    "an event is whole: " + events[i]);
        }
        assertEquals("", events[2 * EVENTS]);
    }
}
