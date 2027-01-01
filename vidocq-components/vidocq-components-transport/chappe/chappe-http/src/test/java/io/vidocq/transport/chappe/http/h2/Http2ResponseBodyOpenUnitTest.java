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

import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.CANCEL;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.SETTINGS_INITIAL_WINDOW_SIZE;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.TYPE_GOAWAY;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.TYPE_RST_STREAM;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.endOf;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.reset;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.status;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.windowUpdate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.testsupport.h2.H2Peer;
import io.vidocq.transport.chappe.testsupport.h2.H2Wire;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A response body is opened once its stream can send its first bytes (BUG-20270101-106): a peer that leaves a window
 * closed holds no source open, a file body takes one of the permits of its connection while it is open, and a stream
 * that waits for a window or a permit can be interrupted.
 */
@Timeout(60)
class Http2ResponseBodyOpenUnitTest {

    private static final int ENHANCE_YOUR_CALM = 0xb;
    private static final Duration TIGHT = Duration.ofMillis(400);
    private static final Duration ROOMY = Duration.ofSeconds(3);
    private static final Duration WAIT = Duration.ofSeconds(15);

    /** A body of {@code length} zero bytes that counts its openings. */
    private record CountingBody(AtomicInteger opened, int length) implements Body {

        @Override
        public long contentLength() {
            return length;
        }

        @Override
        public InputStream asInputStream() {
            opened.incrementAndGet();
            return new ByteArrayInputStream(new byte[length]);
        }

        @Override
        public Flow.Publisher<ByteBuffer> asPublisher() {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void aBodyIsOpenedOnceItsStreamWindowOpens() throws Exception {
        var opened = new AtomicInteger();
        Handler handler = _ -> Response.ok(new CountingBody(opened, 3_000));
        try (var peer = new H2Peer(handler, Http2SlowPeerTest.config(ROOMY, ROOMY), SETTINGS_INITIAL_WINDOW_SIZE, 0)) {
            peer.send(H2Wire.headers(1, true, H2Wire.get()));

            assertNotNull(peer.await(status(1, "200"), WAIT), "the head is sent");
            assertEquals(0, opened.get(), "a closed stream window holds no body open");

            peer.send(windowUpdate(1, 3_000));

            assertNotNull(peer.await(endOf(1), WAIT), "the body is sent once the window opens");
            assertEquals(1, opened.get());
            assertEquals(3_000, peer.dataBytes(1));
        }
    }

    @Test
    void aBodyIsNotOpenedForAStreamWhoseWindowStaysClosed() throws Exception {
        var opened = new AtomicInteger();
        Handler handler = _ -> Response.ok(new CountingBody(opened, 3_000));
        try (var peer = new H2Peer(handler, Http2SlowPeerTest.config(ROOMY, TIGHT), SETTINGS_INITIAL_WINDOW_SIZE, 0)) {
            peer.send(H2Wire.headers(1, true, H2Wire.get()));

            var reset = peer.await(reset(1), WAIT);

            assertNotNull(reset, "the stream is cut once it waited writeTimeout");
            assertEquals(CANCEL, reset.errorCode());
            assertEquals(0, opened.get(), "a body never opened needs no release");
        }
    }

    @Test
    void aBodyIsNotOpenedForAConnectionWhoseWindowStaysClosed() throws Exception {
        var opened = new AtomicInteger();
        Handler handler = _ -> Response.ok(new CountingBody(opened, 65_535));
        try (var peer = new H2Peer(handler, Http2SlowPeerTest.config(ROOMY, TIGHT))) {
            peer.send(H2Wire.headers(1, true, H2Wire.get()));
            assertNotNull(peer.await(endOf(1), WAIT), "the first stream spends the connection window");
            assertEquals(1, opened.get());

            peer.send(H2Wire.headers(3, true, H2Wire.get()));
            var goaway = peer.await(f -> f.type() == TYPE_GOAWAY, WAIT);

            assertNotNull(goaway, "the connection ends: its window stayed closed for writeTimeout");
            assertEquals(ENHANCE_YOUR_CALM, goaway.errorCode());
            assertEquals(1, opened.get(), "the second stream opened nothing");
        }
    }

    @Test
    void aStreamInterruptedWhileWaitingForItsWindowIsResetWithoutOpeningItsBody() throws Exception {
        var opened = new AtomicInteger();
        var threads = new CopyOnWriteArrayList<Thread>();
        Handler handler = _ -> {
            threads.add(Thread.currentThread());
            return Response.ok(new CountingBody(opened, 3_000));
        };
        try (var peer = new H2Peer(handler, Http2SlowPeerTest.config(ROOMY, ROOMY), SETTINGS_INITIAL_WINDOW_SIZE, 0)) {
            peer.send(H2Wire.headers(1, true, H2Wire.get()));
            assertNotNull(peer.await(status(1, "200"), WAIT));
            Thread waiting = threads.getFirst();
            awaitState(waiting, Thread.State.TIMED_WAITING);

            waiting.interrupt();

            assertNotNull(peer.await(reset(1), WAIT), "the stream is reset");
            assertEquals(0, opened.get());
        }
    }

    @Test
    void aStreamWaitingForAFilePermitIsInterruptedAndGivesUpWithoutSending(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("file.bin");
        Files.write(file, new byte[4_096]);
        var threads = new CopyOnWriteArrayList<Thread>();
        Handler handler = _ -> {
            threads.add(Thread.currentThread());
            return Response.ok(Body.ofFile(file));
        };
        int streams = Http2Connection.MAX_OPEN_FILE_BODIES + 1;
        try (var peer = new H2Peer(
                handler,
                Http2SlowPeerTest.config(ROOMY, Duration.ofSeconds(30)),
                SETTINGS_INITIAL_WINDOW_SIZE,
                1_024)) {
            for (int i = 0; i < streams; i++) peer.send(H2Wire.headers(2 * i + 1, true, H2Wire.get()));
            Thread waiting = awaitOneWaitingOnAPermit(threads, streams);

            waiting.interrupt();

            assertNotNull(peer.await(f -> f.type() == TYPE_RST_STREAM, WAIT), "the stream that waited is reset");
        }
    }

    @Test
    void aStreamWaitingForAFilePermitSendsOnceAnotherFileEnds(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("file.bin");
        Files.write(file, new byte[4_096]);
        var threads = new CopyOnWriteArrayList<Thread>();
        Handler handler = _ -> {
            threads.add(Thread.currentThread());
            return Response.ok(Body.ofFile(file));
        };
        int streams = Http2Connection.MAX_OPEN_FILE_BODIES + 1;
        try (var peer = new H2Peer(
                handler,
                Http2SlowPeerTest.config(ROOMY, Duration.ofSeconds(30)),
                SETTINGS_INITIAL_WINDOW_SIZE,
                1_024)) {
            for (int i = 0; i < streams; i++) peer.send(H2Wire.headers(2 * i + 1, true, H2Wire.get()));
            awaitOneWaitingOnAPermit(threads, streams);

            peer.send(windowUpdate(0, 1 << 20));
            for (int i = 0; i < streams; i++) peer.send(windowUpdate(2 * i + 1, 4_096));

            for (int i = 0; i < streams; i++) {
                assertNotNull(peer.await(endOf(2 * i + 1), WAIT), "stream " + (2 * i + 1) + " ends");
                assertEquals(4_096, peer.dataBytes(2 * i + 1));
            }
        }
    }

    /**
     * Waits until all {@code streams} handlers ran and exactly one thread waits without a timeout, for a permit, the
     * others waiting for a window with {@code writeTimeout}; returns it.
     */
    private static Thread awaitOneWaitingOnAPermit(List<Thread> threads, int streams) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (threads.size() == streams) {
                List<Thread> waiting = threads.stream()
                        .filter(t -> t.getState() == Thread.State.WAITING)
                        .toList();
                long parked = threads.stream()
                        .filter(t -> t.getState() == Thread.State.TIMED_WAITING)
                        .count();
                if (waiting.size() == 1 && parked == streams - 1) return waiting.getFirst();
            }
            Thread.sleep(10); // NOSONAR java:S2925 - polls the state of the threads of the connection
        }
        throw new AssertionError("one stream should wait for a file permit, the others for a window");
    }

    private static void awaitState(Thread thread, Thread.State state) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (thread.getState() != state) {
            assertTrue(System.nanoTime() < deadline, "the thread never reached " + state + ": " + thread.getState());
            Thread.sleep(10); // NOSONAR java:S2925 - polls the state of a thread
        }
    }
}
