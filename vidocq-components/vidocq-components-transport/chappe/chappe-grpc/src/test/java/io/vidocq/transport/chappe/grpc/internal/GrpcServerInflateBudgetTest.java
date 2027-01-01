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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.ConnectionInfo;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2Stream;
import io.vidocq.transport.chappe.http.internal.OrphanedHandlers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The inflated gzip messages held by the gRPC calls of all the connections of the server share one budget on top of
 * the one of each connection: connections that each stay within their own budget cannot, together, hold more than
 * the server-wide one allows, and what a call holds goes back when it ends, however it ends.
 */
@Timeout(10)
class GrpcServerInflateBudgetTest {

    private static final int MAX = GrpcFrameReader.DEFAULT_MAX_MESSAGE_SIZE;
    private static final int SMALL = GrpcInflateBudget.SMALL_MESSAGE;
    private static final int SIZE = 4 * SMALL;

    @Test
    void theDefaultServerBudgetIsEightConnectionBudgets() {
        assertEquals(GrpcServerInflateBudget.DEFAULT_LIMIT, 8L * GrpcInflateBudget.DEFAULT_LIMIT);
        assertEquals(GrpcServerInflateBudget.DEFAULT_LIMIT, GrpcServerInflateBudget.limitFrom(null));
    }

    @Test
    void aServerBudgetPropertyThatIsNotACountOfBytesKeepsTheDefault() {
        assertEquals(0, GrpcServerInflateBudget.limitFrom("0"));
        assertEquals(1_048_576, GrpcServerInflateBudget.limitFrom(" 1048576 "));
        for (String bad : new String[] {"", "-1", "1GiB", "1e9", "99999999999999999999"}) {
            assertEquals(GrpcServerInflateBudget.DEFAULT_LIMIT, GrpcServerInflateBudget.limitFrom(bad), bad);
        }
    }

    @Test
    void aNegativeServerLimitIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new GrpcServerInflateBudget(-1));
    }

    /** Each connection is within its own budget; together they pass the server's: the later ones are refused. */
    @Test
    void connectionsWithinTheirOwnBudgetAreRefusedOncePastTheServerBudget() throws IOException {
        var server = new GrpcServerInflateBudget(3L * SIZE);
        var inflations = new ArrayList<GrpcInflation>();
        for (int i = 0; i < 3; i++) {
            var inflation = call(server, MAX, null);
            assertEquals(SIZE, inflation.decompress(gzip(new byte[SIZE])).length);
            inflations.add(inflation);
        }
        assertEquals(3L * SIZE, server.held());

        var late = call(server, MAX, null);
        var refusal = assertThrows(GrpcMessageTooLargeException.class, () -> late.decompress(gzip(new byte[SIZE])));

        assertTrue(refusal.getMessage().contains("server"), refusal.getMessage());
        assertEquals(3L * SIZE, server.held(), "the refused message holds nothing");

        inflations.getFirst().end();
        assertEquals(2L * SIZE, server.held());
        assertEquals(SIZE, late.decompress(gzip(new byte[SIZE])).length, "the room given back is there again");
        late.end();
        inflations.forEach(GrpcInflation::end);
        assertEquals(0, server.held());
    }

    /** A small message is granted only while the server has the room for it: there is no free floor any more. */
    @Test
    void aSmallMessageIsRefusedOnceTheServerHasNoRoomForIt() {
        var server = new GrpcServerInflateBudget(0);

        var refusal = assertThrows(GrpcMessageTooLargeException.class, () -> call(server, MAX, null)
                .decompress(gzip(new byte[10])));

        assertTrue(refusal.getMessage().contains("server"), refusal.getMessage());
        assertEquals(0, server.held());
    }

    @Test
    void aSmallMessageIsDeliveredWhileTheServerHasRoomForIt() throws IOException {
        var server = new GrpcServerInflateBudget(SMALL + 10L);
        var inflation = call(server, 0, null);

        assertEquals(SMALL, inflation.decompress(gzip(new byte[SMALL])).length, "a connection at its limit: the floor");
        assertEquals(SMALL, server.held(), "small messages are charged too");
        var refusal = assertThrows(
                GrpcMessageTooLargeException.class, () -> call(server, 0, null).decompress(gzip(new byte[SMALL])));
        assertTrue(refusal.getMessage().contains("server"), refusal.getMessage());
        assertEquals(SMALL, server.held(), "the refused message holds nothing");
        inflation.end();
        assertEquals(0, server.held());
    }

    /** The excess of the small messages no longer grows with the calls: the server's budget is never passed. */
    @Test
    void manySmallMessagesNeverHoldMoreThanTheServerBudget() throws IOException {
        var server = new GrpcServerInflateBudget(10L * SMALL);
        int accepted = 0;
        var inflations = new ArrayList<GrpcInflation>();
        for (int call = 0; call < 200; call++) {
            var inflation = call(server, 0, null);
            try {
                inflation.decompress(gzip(new byte[SMALL]));
                accepted++;
            } catch (GrpcMessageTooLargeException _) {
                // refused: no room left
            }
            inflations.add(inflation);
        }
        assertEquals(10, accepted);
        assertEquals(10L * SMALL, server.held());
        inflations.forEach(GrpcInflation::end);
        assertEquals(0, server.held());
    }

    /** A client address holds at most a quarter of the budget, however many connections it opens. */
    @Test
    void oneClientAddressCannotHoldMoreThanAQuarterOfTheServerBudget() throws IOException {
        var server = new GrpcServerInflateBudget(8L * SIZE);
        assertEquals(2L * SIZE, server.peerLimit());
        var inflations = new ArrayList<GrpcInflation>();
        for (int connection = 0; connection < 2; connection++) {
            var inflation = call(server, MAX, "a client");
            assertEquals(SIZE, inflation.decompress(gzip(new byte[SIZE])).length);
            inflations.add(inflation);
        }

        var refusal = assertThrows(GrpcMessageTooLargeException.class, () -> call(server, MAX, "a client")
                .decompress(gzip(new byte[SIZE])));

        assertTrue(refusal.getMessage().contains("client address"), refusal.getMessage());
        assertEquals(2L * SIZE, server.held("a client"));
        assertEquals(2L * SIZE, server.held());
        // the other clients still have the rest of the server's room
        var other = call(server, MAX, "another client");
        assertEquals(SIZE, other.decompress(gzip(new byte[SIZE])).length);
        assertEquals(SIZE, server.held("another client"));
        // and what the client gave back is its room again
        inflations.getFirst().end();
        assertEquals(SIZE, server.held("a client"));
        assertEquals(SIZE, call(server, MAX, "a client").decompress(gzip(new byte[SIZE])).length);
        other.end();
    }

    @Test
    void theSmallMessagesOfOneClientAddressAreBoundedByItsShareToo() throws IOException {
        var server = new GrpcServerInflateBudget(8L * SMALL);
        int accepted = 0;
        for (int call = 0; call < 50; call++) {
            try {
                call(server, 0, "a client").decompress(gzip(new byte[SMALL]));
                accepted++;
            } catch (GrpcMessageTooLargeException _) {
                // refused: its share is spent
            }
        }
        assertEquals(2, accepted, "a quarter of eight small messages");
        assertEquals(SMALL, call(server, 0, "another client").decompress(gzip(new byte[SMALL])).length);
    }

    /** The status goes to the client: it holds no count of what the server has left. */
    @Test
    void theRefusalsForTheServerBudgetCarryNoCountOfTheRoomLeft() throws IOException {
        var server = new GrpcServerInflateBudget(4L * SIZE);
        call(server, MAX, "a client").decompress(gzip(new byte[SIZE]));

        var forTheShare = assertThrows(GrpcMessageTooLargeException.class, () -> call(server, MAX, "a client")
                .decompress(gzip(new byte[2 * SIZE])));
        call(server, MAX, "b").decompress(gzip(new byte[SIZE]));
        call(server, MAX, "c").decompress(gzip(new byte[SIZE]));
        call(server, MAX, "d").decompress(gzip(new byte[SIZE]));
        var forTheServer = assertThrows(
                GrpcMessageTooLargeException.class, () -> call(server, MAX, "e").decompress(gzip(new byte[SIZE])));

        assertFalse(forTheShare.getMessage().matches(".*\\d.*"), forTheShare.getMessage());
        assertFalse(forTheServer.getMessage().matches(".*\\d.*"), forTheServer.getMessage());
    }

    /** The budget of a call is the one of the address the request came from. */
    @Test
    void aCallIsChargedToTheShareOfTheAddressOfItsRequest() throws Exception {
        var connection = connection();
        var stream = gzipStream(new byte[SIZE]);
        stream.request().setRemoteAddress(new InetSocketAddress("192.0.2.7", 40_000));
        var call = new GrpcCallImpl(stream, stream.request(), connection);
        var peer = connection
                .attachment(GrpcInflateBudget.class, GrpcInflateBudget::new)
                .peer();

        assertEquals(OrphanedHandlers.peerOf(new InetSocketAddress("192.0.2.7", 1)), peer);
        assertNotNull(call);
    }

    @Test
    void theConnectionBudgetStillRefusesWhenTheServerHasRoom() throws IOException {
        var server = new GrpcServerInflateBudget(100L * SIZE);
        var budget = new GrpcInflateBudget(SIZE, server);
        var first = new GrpcInflation(budget, MAX);
        first.decompress(gzip(new byte[SIZE]));

        var refusal = assertThrows(GrpcMessageTooLargeException.class, () -> new GrpcInflation(budget, MAX)
                .decompress(gzip(new byte[SIZE])));

        assertTrue(refusal.getMessage().contains("its connection's budget"), refusal.getMessage());
        assertEquals(SIZE, server.held());
        first.end();
        assertEquals(0, server.held());
    }

    @Test
    void aSingleConnectionWithinBothBudgetsWorks() throws IOException {
        var server = new GrpcServerInflateBudget(2L * SIZE);
        var budget = new GrpcInflateBudget(2L * SIZE, server);
        var inflation = new GrpcInflation(budget, MAX);

        assertEquals(SIZE, inflation.decompress(gzip(new byte[SIZE])).length);
        inflation.releaseHeld(); // the handler asks for its next message
        assertEquals(0, server.held());
        assertEquals(SIZE, inflation.decompress(gzip(new byte[SIZE])).length);
        assertEquals(SIZE, server.held());
        inflation.end();
        assertEquals(0, server.held());
        assertEquals(0, budget.held());
    }

    @Test
    void whatAnInflationDoesNotKeepGoesBackToTheServer() throws IOException {
        var server = new GrpcServerInflateBudget(10L * SIZE);
        var budget = new GrpcInflateBudget(MAX, server);

        assertThrows(IOException.class, () -> new GrpcInflation(budget, MAX).decompress(new byte[] {1, 2, 3}));
        assertEquals(0, server.held(), "not gzip");
        assertThrows(GrpcMessageTooLargeException.class, () -> new GrpcInflation(budget, 1024)
                .decompress(gzip(new byte[1025])));
        assertEquals(0, server.held(), "past the size limit");
        assertEquals(3, new GrpcInflation(budget, MAX).decompress(gzip(new byte[3])).length);
        assertEquals(3, server.held(), "a short message is charged what it is, not the room it was given");
    }

    /** A call on a real connection: the shared counter rises with its message and returns to where it was. */
    @Test
    void theSharedBudgetGoesBackWhenTheHandlerEndsAndWhenTheStreamIsCancelled() throws Exception {
        var shared = GrpcServerInflateBudget.shared();
        long before = shared.held();
        var connection = connection();
        var stream = gzipStream(new byte[SIZE]);
        var call = new GrpcCallImpl(stream, stream.request(), connection);
        var during = new AtomicLong(-1);

        GrpcCallImpl.run(call, c -> {
            c.receive();
            during.set(shared.held());
        });
        assertEquals(before + SIZE, during.get());
        assertEquals(before, shared.held());

        var cancelled = gzipStream(new byte[SIZE]);
        var secondCall = new GrpcCallImpl(cancelled, cancelled.request(), connection);
        var read = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            try {
                read.await();
                cancelled.cancel();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        GrpcCallImpl.run(secondCall, c -> {
            c.receive();
            read.countDown();
            c.receive();
        });
        assertEquals(before, shared.held());
    }

    /** A call of the client address {@code peer} on a connection whose budget is {@code connectionLimit}. */
    private static GrpcInflation call(GrpcServerInflateBudget server, long connectionLimit, Object peer) {
        return new GrpcInflation(new GrpcInflateBudget(connectionLimit, server, peer), MAX);
    }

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
