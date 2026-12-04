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
package io.vidocq.chappe.http.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;

import io.vidocq.chappe.api.GrpcCall;
import io.vidocq.chappe.api.GrpcHandler;
import io.vidocq.chappe.api.GrpcWebDispatch;
import io.vidocq.chappe.api.Response;
import io.vidocq.chappe.api.ServerConfig;
import io.vidocq.chappe.http.ConnectionInfo;
import io.vidocq.chappe.http.h2.Http2Connection;
import io.vidocq.chappe.http.h2.Http2Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The inflated gzip messages the gRPC calls of one connection hold at once share a budget (BUG-20261204-04): a
 * call is charged the inflated size of its last message until its handler asks for the next one or ends, however
 * it ends; a message past what is left is refused, and charges nothing.
 */
@Timeout(10)
class GrpcInflateBudgetTest {

    private static final int MAX = GrpcFrameReader.DEFAULT_MAX_MESSAGE_SIZE;
    private static final int SIZE = 64 * 1024;

    @Test
    void theDefaultBudgetHoldsEightMessagesOfTheMaximumSize() {
        assertEquals(8L * MAX, new GrpcInflateBudget().limit());
    }

    @Test
    void aNegativeLimitIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new GrpcInflateBudget(-1));
    }

    @Test
    void aMessagePastWhatIsLeftIsRefusedAndChargesNothing() throws IOException {
        var budget = new GrpcInflateBudget(3L * SIZE / 2);
        var first = new GrpcInflation(budget, MAX);
        var second = new GrpcInflation(budget, MAX);
        first.decompress(gzip(new byte[SIZE]));

        var refusal = assertThrows(GrpcMessageTooLargeException.class, () -> second.decompress(gzip(new byte[SIZE])));

        assertTrue(refusal.getMessage().contains("budget of " + budget.limit()), refusal.getMessage());
        assertEquals(SIZE, budget.held(), "the refused message holds nothing, the first still holds its share");
        first.releaseHeld();
        assertEquals(SIZE, second.decompress(gzip(new byte[SIZE])).length, "the share given back is there again");
        assertEquals(SIZE, budget.held());
    }

    @Test
    void aMessageThatFillsTheBudgetExactlyIsDelivered() throws IOException {
        var budget = new GrpcInflateBudget(SIZE);

        assertEquals(SIZE, new GrpcInflation(budget, MAX).decompress(gzip(new byte[SIZE])).length);
        assertEquals(
                0,
                new GrpcInflation(budget, MAX).decompress(gzip(new byte[0])).length,
                "an empty message fits a full budget");
    }

    @Test
    void aMessagePastTheSizeLimitChargesNothing() {
        var budget = new GrpcInflateBudget();
        var inflation = new GrpcInflation(budget, 1024);

        var refusal =
                assertThrows(GrpcMessageTooLargeException.class, () -> inflation.decompress(gzip(new byte[1025])));

        assertEquals("gRPC message exceeds the max size of 1024 bytes", refusal.getMessage());
        assertEquals(0, budget.held());
    }

    @Test
    void aMessageThatIsNotGzipChargesNothing() throws IOException {
        var budget = new GrpcInflateBudget();

        assertThrows(IOException.class, () -> new GrpcInflation(budget, MAX).decompress(new byte[] {1, 2, 3}));
        assertEquals(0, budget.held());
        assertEquals(3, new GrpcInflation(budget, MAX).decompress(gzip(new byte[3])).length, "the lock is free");
    }

    @Test
    void aMessageReadAfterTheHandlerEndedIsNotKept() throws IOException {
        var budget = new GrpcInflateBudget();
        var inflation = new GrpcInflation(budget, MAX);
        inflation.end();

        assertEquals(SIZE, inflation.decompress(gzip(new byte[SIZE])).length);
        assertEquals(0, budget.held());
    }

    @Test
    void aCallHoldsTheShareOfItsLastMessageUntilItAsksForTheNext() throws IOException {
        var connection = connection();
        var stream = gzipStream(new byte[SIZE], new byte[SIZE / 2]);
        stream.signalEndStream();
        var call = new GrpcCallImpl(stream, stream.request(), connection);
        var budget = connection.grpcInflateBudget();

        call.receive();
        assertEquals(SIZE, budget.held());
        call.receive();
        assertEquals(SIZE / 2, budget.held());
        assertNull(call.receive());
        assertEquals(0, budget.held());
    }

    @Test
    void theShareIsGivenBackWhenTheHandlerReturns() throws Exception {
        assertGivenBackOnceTheHandlerEnds(gzipStream(new byte[SIZE]), _ -> {});
    }

    @Test
    void theShareIsGivenBackWhenTheHandlerThrows() throws Exception {
        assertGivenBackOnceTheHandlerEnds(gzipStream(new byte[SIZE]), _ -> {
            throw new IllegalStateException("handler failure");
        });
    }

    @Test
    void theShareIsGivenBackWhenThePeerResetsTheStreamTheHandlerReads() throws Exception {
        var stream = gzipStream(new byte[SIZE]);
        var firstRead = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            try {
                firstRead.await();
                stream.cancel(); // what a RST_STREAM from the peer does
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        assertGivenBackOnceTheHandlerEnds(stream, call -> {
            firstRead.countDown();
            call.receive(); // blocks for a second message, until the reset fails it
        });
    }

    /** The handler holds its message, not reading, and stops once it sees the reset. */
    @Test
    void theShareIsGivenBackWhenThePeerResetsTheStreamOfAHandlerHoldingItsMessage() throws Exception {
        var stream = gzipStream(new byte[SIZE]);
        var firstRead = new CountDownLatch(1);
        var reset = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            try {
                firstRead.await();
                stream.cancel();
                reset.countDown();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        assertGivenBackOnceTheHandlerEnds(stream, call -> {
            firstRead.countDown();
            reset.await();
            if (call.isCancelled()) throw new IOException("stream reset by the peer");
        });
    }

    @Test
    void theShareIsGivenBackWhenTheDeadlineEndsTheCall() throws Exception {
        var stream = gzipStream(new byte[SIZE]);
        stream.request().addHeader("grpc-timeout", "50m");
        assertGivenBackOnceTheHandlerEnds(stream, GrpcCall::receive); // blocks until the watchdog cancels it
    }

    @Test
    void theShareOfAGrpcWebCallIsGivenBackWhenTheHandlerReturns() throws Exception {
        var connection = connection();
        var stream = gzipStream(new byte[SIZE]);
        var call = new GrpcWebCallImpl(stream, stream.request(), connection, GrpcWebDispatch.Mode.BINARY);
        var during = new AtomicLong(-1);

        GrpcWebCallImpl.run(call, c -> {
            c.receive();
            during.set(connection.grpcInflateBudget().held());
        });

        assertEquals(SIZE, during.get());
        assertEquals(0, connection.grpcInflateBudget().held());
    }

    /**
     * Runs a gRPC call on {@code stream}: its handler reads the first message, notes what the connection holds,
     * then goes on with {@code rest}. The call holds the message's share while it runs, and nothing once
     * {@code run} returned.
     */
    private static void assertGivenBackOnceTheHandlerEnds(Http2Stream stream, GrpcHandler rest) throws Exception {
        var connection = connection();
        var call = new GrpcCallImpl(stream, stream.request(), connection);
        var during = new AtomicLong(-1);

        GrpcCallImpl.run(call, c -> {
            c.receive();
            during.set(connection.grpcInflateBudget().held());
            rest.handle(c);
        });

        assertEquals(SIZE, during.get(), "the handler holds its message's share");
        assertEquals(0, connection.grpcInflateBudget().held(), "the share is given back once the handler ended");
    }

    /** An open stream announcing {@code grpc-encoding: gzip}, its body holding {@code messages}, still open. */
    private static Http2Stream gzipStream(byte[]... messages) throws IOException {
        var stream = new Http2Stream(1, 65_535, 65_535);
        stream.open();
        stream.request().addHeader("grpc-encoding", "gzip");
        for (byte[] message : messages) {
            stream.offerData(ByteBuffer.wrap(GrpcFrameWriter.encode(gzip(message), true)));
        }
        return stream;
    }

    private static Http2Connection connection() {
        return new Http2Connection(
                Channels.newChannel(new ByteArrayInputStream(new byte[0])),
                Channels.newChannel(new ByteArrayOutputStream()),
                new ConnectionInfo(0, null, null, null),
                _ -> Response.ok("unused"),
                ServerConfig.DEFAULT,
                ByteBuffer.allocate(0));
    }

    private static byte[] gzip(byte[] bytes) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var gz = new GZIPOutputStream(out)) {
            gz.write(bytes);
        }
        return out.toByteArray();
    }
}
