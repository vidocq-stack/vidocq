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
package io.vidocq.transport.chappe.http.h2;

import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.testsupport.h2.H2Peer;
import io.vidocq.transport.chappe.testsupport.h2.H2Wire;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A stream stops counting against SETTINGS_MAX_CONCURRENT_STREAMS once it is closed (RFC 9113 §5.1.2): once the
 * request ended and the server sent END_STREAM. A client that opens a new stream as soon as it reads the END_STREAM
 * of one of its 100 streams is within the limit. The place of a stream's handler was given back only once the
 * handler's thread ended, after the response was sent and its body released, so such a stream was refused, {@code
 * REFUSED_STREAM}, while the thread was still on its way out (BUG-20261211-06).
 */
@Timeout(60)
class Http2StreamSlotUnitTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final int MAX_CONCURRENT_STREAMS = 100;

    /** Held by every response body's release, so each handler's thread stays on its way out until the test ends. */
    private final CountDownLatch released = new CountDownLatch(1);

    @Test
    void aStreamOpenedOnceAnotherEndedIsServedWhileItsThreadIsOnItsWayOut() throws Exception {
        try (var peer = new H2Peer(_ -> Response.ok(new HeldBody(released)), ServerConfig.DEFAULT)) {
            try {
                for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++) {
                    peer.send(H2Wire.headers(2 * i + 1, true, H2Wire.get()));
                }
                for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++) {
                    assertNotNull(peer.await(endOf(2 * i + 1), WAIT), "stream " + (2 * i + 1) + " ends");
                }

                int next = 2 * MAX_CONCURRENT_STREAMS + 1;
                peer.send(H2Wire.headers(next, true, H2Wire.get()));

                assertNotNull(
                        peer.await(status(next, "200"), WAIT), "the stream opened after the others ended is served");
                assertNull(peer.await(reset(next), Duration.ZERO), "and not refused");
            } finally {
                released.countDown();
            }
        }
    }

    /**
     * The place a handler gives back when its response ends is bounded: handlers that run on after their stream
     * closed (here, a response body whose release blocks) take at most {@code max} more places. Once they hold them
     * all, a handler keeps its place until its thread ends, and a new stream is refused. Without the bound, 20 waves
     * of 100 streams started 2000 handlers on a connection whose limit is 100 (BUG-20261211-06).
     */
    @Test
    void handlersThatRunOnAfterTheirStreamClosedAreBounded() throws Exception {
        int waves = 20;
        var inRelease = new CountDownLatch(2 * MAX_CONCURRENT_STREAMS);
        var handlers = new AtomicInteger();
        int served = 0;
        int refused = 0;
        try (var peer = new H2Peer(
                _ -> {
                    handlers.incrementAndGet();
                    return Response.ok(new HeldBody(released, inRelease));
                },
                ServerConfig.DEFAULT)) {
            try {
                int streamId = 1;
                for (int wave = 0; wave < waves; wave++) {
                    int first = streamId;
                    for (int i = 0; i < MAX_CONCURRENT_STREAMS; i++, streamId += 2) {
                        peer.send(H2Wire.headers(streamId, true, H2Wire.get()));
                    }
                    for (int id = first; id < streamId; id += 2) {
                        var frame = peer.await(endOf(id).or(reset(id)), WAIT);
                        assertNotNull(frame, "stream " + id + " ends or is refused");
                        if (frame.type() == TYPE_RST_STREAM) refused++;
                        else served++;
                    }
                }

                assertTrue(inRelease.await(WAIT.toSeconds(), TimeUnit.SECONDS), "the handlers served reach release");
                assertEquals(2 * MAX_CONCURRENT_STREAMS, served, "max handlers, and max more on their way out");
                assertEquals(2 * MAX_CONCURRENT_STREAMS, handlers.get(), "no other handler ran");
                assertEquals((waves - 2) * MAX_CONCURRENT_STREAMS, refused, "the others are refused");
            } finally {
                released.countDown();
            }
        }
    }

    /** A body of two bytes whose release waits for {@code released}. */
    private record HeldBody(CountDownLatch released, CountDownLatch inRelease) implements Body {

        HeldBody(CountDownLatch released) {
            this(released, new CountDownLatch(0));
        }

        private static final Body TEXT = Body.of("ok");

        @Override
        public long contentLength() {
            return TEXT.contentLength();
        }

        @Override
        public InputStream asInputStream() {
            return TEXT.asInputStream();
        }

        @Override
        public Flow.Publisher<ByteBuffer> asPublisher() {
            return TEXT.asPublisher();
        }

        @Override
        public void release() {
            inRelease.countDown();
            try {
                released.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
