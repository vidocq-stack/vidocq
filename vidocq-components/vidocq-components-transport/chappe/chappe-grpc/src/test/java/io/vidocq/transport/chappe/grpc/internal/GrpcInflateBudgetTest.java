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
package io.vidocq.transport.chappe.grpc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcHandler;
import io.vidocq.transport.chappe.http.ConnectionInfo;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The inflated gzip messages the gRPC calls of one connection hold at once share a budget (BUG-20261204-04): a
 * call is charged the inflated size of its last message until its handler asks for the next one, completes the call
 * or ends, however it ends; a message past what is left is refused, and charges nothing, unless it is small.
 */
@Timeout(10)
class GrpcInflateBudgetTest {

    private static final int MAX = GrpcFrameReader.DEFAULT_MAX_MESSAGE_SIZE;
    private static final int SMALL = GrpcInflateBudget.SMALL_MESSAGE;
    /** A message larger than the ones always accepted. */
    private static final int SIZE = 4 * SMALL;

    @Test
    void theDefaultBudgetHoldsEightMessagesOfTheMaximumSize() {
        assertEquals(GrpcInflateBudget.DEFAULT_LIMIT, 8L * MAX);
        assertEquals(GrpcInflateBudget.DEFAULT_LIMIT, GrpcInflateBudget.limitFrom(null));
    }

    @Test
    void aNegativeLimitIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new GrpcInflateBudget(-1));
    }

    @Test
    void theSystemPropertySetsTheBudgetOfTheNextConnections() {
        String before = System.getProperty(GrpcInflateBudget.LIMIT_PROPERTY);
        System.setProperty(GrpcInflateBudget.LIMIT_PROPERTY, "1048576");
        try {
            assertEquals(1_048_576, new GrpcInflateBudget().limit());
            assertEquals(
                    1_048_576,
                    connection()
                            .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                            .limit());
        } finally {
            if (before == null) System.clearProperty(GrpcInflateBudget.LIMIT_PROPERTY);
            else System.setProperty(GrpcInflateBudget.LIMIT_PROPERTY, before);
        }
    }

    @Test
    void aBudgetPropertyThatIsNotACountOfBytesKeepsTheDefault() {
        assertEquals(0, GrpcInflateBudget.limitFrom("0"));
        assertEquals(268_435_456, GrpcInflateBudget.limitFrom(" 268435456 "));
        for (String bad : new String[] {"", "-1", "32MiB", "1e9", "99999999999999999999"}) {
            assertEquals(GrpcInflateBudget.DEFAULT_LIMIT, GrpcInflateBudget.limitFrom(bad), bad);
        }
    }

    /** Eight calls hold the whole budget: a small message of another call still gets through. */
    @Test
    void aSmallMessageIsDeliveredWhateverIsLeft() throws IOException {
        var budget = new GrpcInflateBudget(MAX);
        new GrpcInflation(budget, MAX).decompress(gzip(new byte[MAX]));

        assertEquals(10, new GrpcInflation(budget, MAX).decompress(gzip(new byte[10])).length);
        assertEquals(SMALL, new GrpcInflation(budget, MAX).decompress(gzip(new byte[SMALL])).length);
        assertEquals(MAX + 10L + SMALL, budget.held(), "small messages are charged too");
        assertThrows(GrpcMessageTooLargeException.class, () -> new GrpcInflation(budget, MAX)
                .decompress(gzip(new byte[SMALL + 1])));
    }

    /** The refusal names the budget, at the read that met it and at every later read of the call. */
    @Test
    void aRefusalForTheBudgetDoesNotClaimTheSizeLimit() throws IOException {
        var budget = new GrpcInflateBudget(0);
        var reader = new GrpcFrameReader(MAX, new GrpcInflation(budget, MAX));
        var body = new ByteArrayInputStream(GrpcFrameWriter.encode(gzip(new byte[SIZE]), true));

        var first = assertThrows(GrpcMessageTooLargeException.class, () -> reader.readMessage(body));
        var later = assertThrows(GrpcMessageTooLargeException.class, () -> reader.readMessage(body));

        assertEquals(
                "gRPC message inflates past the 0 bytes left of its connection's budget of 0 bytes",
                first.getMessage());
        assertEquals(first.getMessage(), later.getMessage());
    }

    @Test
    void theShareIsGivenBackWhenTheHandlerCompletesTheCall() throws Exception {
        var connection = connection();
        var stream = gzipStream(new byte[SIZE]);
        var call = new GrpcCallImpl(stream, stream.request(), connection);

        assertGivenBackOnComplete(connection, handler -> GrpcCallImpl.run(call, handler));
    }

    @Test
    void theShareIsGivenBackWhenTheHandlerCompletesAGrpcWebCall() throws Exception {
        var connection = connection();
        var stream = gzipStream(new byte[SIZE]);
        var call = new GrpcWebCallImpl(stream, stream.request(), connection, GrpcWebDispatch.Mode.BINARY);

        assertGivenBackOnComplete(connection, handler -> GrpcWebCallImpl.run(call, handler));
    }

    /**
     * The deadline completes the call while its handler still holds its message: the share stays charged until
     * the handler ends.
     */
    @Test
    void theDeadlineDoesNotGiveBackTheShareOfAHandlerStillHoldingItsMessage() throws IOException {
        var statusWritten = new CountDownLatch(1);
        var connection = connection(new SignallingChannel(statusWritten));
        var stream = gzipStream(new byte[SIZE]);
        stream.request().addHeader("grpc-timeout", "50m");
        var call = new GrpcCallImpl(stream, stream.request(), connection);
        var afterTheStatus = new AtomicLong(-1);

        GrpcCallImpl.run(call, c -> {
            c.receive();
            statusWritten.await(); // the watchdog's DEADLINE_EXCEEDED is the call's first write
            afterTheStatus.set(connection
                    .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                    .held());
        });

        assertEquals(SIZE, afterTheStatus.get());
        assertEquals(
                0,
                connection
                        .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                        .held());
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
        var budget = connection.attachment(GrpcInflateBudget.class, GrpcInflateBudget::new);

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
            during.set(connection
                    .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                    .held());
        });

        assertEquals(SIZE, during.get());
        assertEquals(
                0,
                connection
                        .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                        .held());
    }

    /**
     * Runs a gRPC call on {@code stream}: its handler reads the first message, notes what the connection holds,
     * then goes on with {@code rest}. The call holds the message's share while it runs, and nothing once
     * {@code run} returned.
     */
    private static void assertGivenBackOnceTheHandlerEnds(Http2Stream stream, GrpcHandler rest) {
        var connection = connection();
        var call = new GrpcCallImpl(stream, stream.request(), connection);
        var during = new AtomicLong(-1);

        GrpcCallImpl.run(call, c -> {
            c.receive();
            during.set(connection
                    .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                    .held());
            rest.handle(c);
        });

        assertEquals(SIZE, during.get(), "the handler holds its message's share");
        assertEquals(
                0,
                connection
                        .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                        .held(),
                "the share is given back once the handler ended");
    }

    /**
     * Runs {@code call} with a handler that reads its message, completes the call, then notes what the connection
     * holds while it lingers: nothing.
     */
    private static void assertGivenBackOnComplete(Http2Connection connection, Runner runner) throws IOException {
        var afterComplete = new AtomicLong(-1);
        var whileReading = new AtomicLong(-1);

        runner.run(c -> {
            c.receive();
            whileReading.set(connection
                    .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                    .held());
            c.complete(0, "");
            afterComplete.set(connection
                    .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                    .held());
        });

        assertEquals(SIZE, whileReading.get());
        assertEquals(0, afterComplete.get(), "the client has its status: the call holds nothing any more");
        assertEquals(
                0,
                connection
                        .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                        .held());
    }

    @FunctionalInterface
    private interface Runner {
        void run(GrpcHandler handler) throws IOException;
    }

    /** Discards what the connection writes, and counts down {@code written} at its first write. */
    private record SignallingChannel(CountDownLatch written) implements WritableByteChannel {

        @Override
        public int write(ByteBuffer src) {
            int length = src.remaining();
            src.position(src.limit());
            written.countDown();
            return length;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // nothing to release
        }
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
        return connection(Channels.newChannel(new ByteArrayOutputStream()));
    }

    private static Http2Connection connection(WritableByteChannel out) {
        return new Http2Connection(
                Channels.newChannel(new ByteArrayInputStream(new byte[0])),
                out,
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
