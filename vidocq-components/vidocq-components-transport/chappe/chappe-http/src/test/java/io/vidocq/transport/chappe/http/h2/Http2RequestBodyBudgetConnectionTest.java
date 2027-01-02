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

import static io.vidocq.transport.chappe.testsupport.h2.H2Wire.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.transport.chappe.http.ConnectionInfo;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The request body a handler leaves unread is dropped as soon as the handler returned its response, not when the
 * response ends, and what the streams hold unread is charged to the request body budget: a frame past it resets its
 * stream.
 */
@Timeout(60)
class Http2RequestBodyBudgetConnectionTest {

    private static final int ENHANCE_YOUR_CALM = 0xb;
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private final CountDownLatch clientEnded = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final ByteArrayOutputStream wire = new ByteArrayOutputStream();
    private Thread connectionThread;

    @AfterEach
    void tearDown() throws InterruptedException {
        release.countDown();
        clientEnded.countDown();
        if (connectionThread != null) connectionThread.join(10_000);
    }

    /** A POST whose headers are sent without END_STREAM, then DATA frames of {@code sizes} bytes. */
    private void connect(Handler handler, Http2RequestBodyBudget budget, int... sizes) {
        var client = new ByteArrayOutputStream();
        client.writeBytes(PREFACE);
        client.writeBytes(frame(TYPE_SETTINGS, 0, 0, new byte[0]));
        client.writeBytes(headers(1, false, request("POST", "http", "localhost")));
        for (int size : sizes) client.writeBytes(frame(TYPE_DATA, 0, 1, new byte[size]));
        var connection = new Http2Connection(
                new HeldChannel(client.toByteArray()),
                Channels.newChannel(wire),
                new ConnectionInfo(0, null, null, null),
                handler,
                ServerConfig.DEFAULT,
                ByteBuffer.allocate(65_536).flip());
        connection.requestBodyBudget(budget);
        connectionThread = Thread.ofVirtual().start(connection::run);
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("the condition never held");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
    }

    /** A response whose body does not end until {@link #release} is open. */
    private Response slowResponse() {
        InputStream blocked = new InputStream() {
            private int sent;

            @Override
            public int read() {
                try {
                    release.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
                return sent++ < 10 ? 'x' : -1;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) {
                int next = read();
                if (next < 0) return -1;
                buffer[offset] = (byte) next;
                return 1;
            }
        };
        return Response.builder()
                .status(StatusCode.OK)
                .body(Body.of(blocked, 10))
                .build();
    }

    @Test
    void anUnreadBodyIsDroppedOnceTheHandlerReturnedItsResponseNotWhenTheResponseEnds() {
        var budget = new Http2RequestBodyBudget(1 << 20);
        var heldWhenItReturned = new long[1];
        connect(
                _ -> {
                    await(() -> budget.held() > 0);
                    heldWhenItReturned[0] = budget.held();
                    return slowResponse();
                },
                budget,
                5_000);

        await(() -> heldWhenItReturned[0] > 0);
        await(() -> budget.held() == 0);

        assertEquals(1, release.getCount(), "the response has not ended");
        assertEquals(5_000, heldWhenItReturned[0], "the body was queued and unread when the handler returned");
    }

    @Test
    void theDataThatArrivesAfterTheResponseWasReturnedIsNotHeld() throws Exception {
        var budget = new Http2RequestBodyBudget(1 << 20);
        var returned = new CountDownLatch(1);
        connect(
                _ -> {
                    returned.countDown();
                    return slowResponse();
                },
                budget,
                1_000,
                1_000,
                1_000);

        assertTrue(returned.await(20, TimeUnit.SECONDS));
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200)); // the frames are read and dropped as they come
        assertEquals(0, budget.held());
    }

    @Test
    void aFramePastTheBudgetResetsItsStreamAndTheConnectionGoesOn() {
        var budget = new Http2RequestBodyBudget(4_000);
        connect(
                _ -> {
                    try {
                        release.await(); // a handler that reads nothing
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    return Response.ok();
                },
                budget,
                3_000,
                3_000);

        await(() -> !resets().isEmpty());

        assertEquals(ENHANCE_YOUR_CALM, resets().get(0)[1]);
        assertEquals(1, resets().get(0)[0]);
        assertFalse(hasGoaway(), "the other streams of the connection are untouched");
        await(() -> budget.held() == 0);
    }

    /** The {stream id, error code} of every RST_STREAM the server wrote. */
    private List<int[]> resets() {
        var found = new ArrayList<int[]>();
        var bytes = ByteBuffer.wrap(wire.toByteArray());
        while (bytes.remaining() >= 9) {
            int length = ((bytes.get() & 0xFF) << 16) | ((bytes.get() & 0xFF) << 8) | (bytes.get() & 0xFF);
            int type = bytes.get() & 0xFF;
            bytes.get();
            int streamId = bytes.getInt() & 0x7FFF_FFFF;
            if (bytes.remaining() < length) break;
            if (type == TYPE_RST_STREAM) found.add(new int[] {streamId, bytes.getInt(bytes.position())});
            bytes.position(bytes.position() + length);
        }
        return found;
    }

    private boolean hasGoaway() {
        var bytes = ByteBuffer.wrap(wire.toByteArray());
        while (bytes.remaining() >= 9) {
            int length = ((bytes.get() & 0xFF) << 16) | ((bytes.get() & 0xFF) << 8) | (bytes.get() & 0xFF);
            int type = bytes.get() & 0xFF;
            bytes.position(bytes.position() + 5);
            if (type == TYPE_GOAWAY) return true;
            if (bytes.remaining() < length) break;
            bytes.position(bytes.position() + length);
        }
        return false;
    }

    /** Serves {@code bytes}, then waits for the end of the client. */
    private final class HeldChannel implements ReadableByteChannel {
        private final ByteBuffer bytes;
        private boolean open = true;

        HeldChannel(byte[] bytes) {
            this.bytes = ByteBuffer.wrap(bytes);
        }

        @Override
        public int read(ByteBuffer dst) {
            if (bytes.hasRemaining()) {
                int n = Math.min(dst.remaining(), bytes.remaining());
                dst.put(bytes.slice(bytes.position(), n));
                bytes.position(bytes.position() + n);
                return n;
            }
            try {
                clientEnded.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return -1;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }
}
