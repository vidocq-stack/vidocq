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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.ConnectionInfo;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The bytes of the messages being received are charged to the budget of the connection and to the server's, for the
 * share of the client address, and given back once received; the guard of a message bounds its reads by the read
 * timeout only when there is one (BUG-20270101-103).
 */
@Timeout(10)
class GrpcReceivedBytesChargeTest {

    private static final int SIZE = 100_000;

    @Test
    void bytesReceivedAreChargedToTheConnectionAndTheServerUntilReleased() throws IOException {
        var server = new GrpcServerInflateBudget(10L * SIZE);
        var budget = new GrpcInflateBudget(2L * SIZE, server, "a client");

        budget.reserveReceived(SIZE);

        assertEquals(SIZE, budget.held());
        assertEquals(SIZE, server.held());
        assertEquals(SIZE, server.held("a client"));

        budget.release(SIZE);

        assertEquals(0, budget.held());
        assertEquals(0, server.held());
    }

    @Test
    void noBytesAreChargedForAnEmptyMessage() throws IOException {
        var server = new GrpcServerInflateBudget(10L * SIZE);
        var budget = new GrpcInflateBudget(2L * SIZE, server, "a client");

        budget.reserveReceived(0);
        budget.reserveReceived(-5);

        assertEquals(0, budget.held());
        assertEquals(0, server.held());
    }

    @Test
    void bytesPastWhatIsLeftOfTheConnectionBudgetAreRefusedAndChargeNothing() throws IOException {
        var server = new GrpcServerInflateBudget(10L * SIZE);
        var budget = new GrpcInflateBudget(SIZE, server, "a client");
        budget.reserveReceived(SIZE - 10);

        var refusal = assertThrows(GrpcMessageTooLargeException.class, () -> budget.reserveReceived(11));

        assertTrue(refusal.getMessage().contains("connection's"), refusal.getMessage());
        assertEquals(SIZE - 10L, budget.held());
        assertEquals(SIZE - 10L, server.held());
    }

    @Test
    void bytesPastWhatIsLeftOfTheServerBudgetAreRefusedAndChargeNothing() {
        var server = new GrpcServerInflateBudget(SIZE);
        var budget = new GrpcInflateBudget(10L * SIZE, server, null);

        var refusal = assertThrows(GrpcMessageTooLargeException.class, () -> budget.reserveReceived(SIZE + 1));

        assertTrue(refusal.getMessage().contains("server's inflate budget"), refusal.getMessage());
        assertFalse(refusal.getMessage().contains("client address"), refusal.getMessage());
        assertEquals(0, budget.held(), "the connection is not charged what the server refused");
        assertEquals(0, server.held());
    }

    @Test
    void bytesPastTheShareOfTheClientAddressAreRefusedAndChargeNothing() {
        var server = new GrpcServerInflateBudget(8L * SIZE);
        var budget = new GrpcInflateBudget(10L * SIZE, server, "a client");

        var refusal = assertThrows(GrpcMessageTooLargeException.class, () -> budget.reserveReceived(3L * SIZE));

        assertTrue(refusal.getMessage().contains("client address"), refusal.getMessage());
        assertEquals(0, budget.held());
        assertEquals(0, server.held());
    }

    @Test
    void aGuardWithoutAReadTimeoutLeavesTheReadsOfAMessageUnbounded() throws Exception {
        for (Duration none : new Duration[] {null, Duration.ZERO, Duration.ofSeconds(-1)}) {
            var budget = new GrpcInflateBudget(SIZE);
            var stream = openStream();
            var guard = new GrpcReceiveGuard(budget, stream, none);
            guard.begin(1_000);
            assertEquals(1_000, budget.held(), "the message is charged: " + none);
            var late = Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(300); // NOSONAR java:S2925 - the DATA arrives late, as a slow sender's does
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                stream.offerData(ByteBuffer.wrap(new byte[] {7}));
            });

            assertEquals(7, stream.createBody().asInputStream().read(), "no bound on the wait: " + none);

            late.join();
            guard.end(1_000);
            assertEquals(0, budget.held());
        }
    }

    @Test
    void aGuardBoundsTheReadsOfAMessageByTheReadTimeout() throws IOException {
        var budget = new GrpcInflateBudget(SIZE);
        var stream = openStream();
        var guard = new GrpcReceiveGuard(budget, stream, Duration.ofMillis(200));
        guard.begin(1_000);

        var failure = assertThrows(
                SocketTimeoutException.class,
                () -> stream.createBody().asInputStream().read());

        assertTrue(stream.endedByIdleTimeout(failure), "the call ends UNAVAILABLE, as an idle one does");
        guard.end(1_000);
        assertEquals(0, budget.held());
    }

    @Test
    void aTextCallWithAnEncodingTheServerDoesNotKnowEndsUnimplementedAndGivesItsBodyBack() throws Exception {
        var budget = new GrpcInflateBudget(10L * SIZE);
        var connection = connection();
        connection.attachment(GrpcInflateBudget.class, () -> budget);
        var stream = openStream();
        stream.request().addHeader("grpc-encoding", "br");
        byte[] text = Base64.getEncoder().encode(GrpcFrameWriter.encode(new byte[1_000], false));
        stream.offerData(ByteBuffer.wrap(text));
        stream.signalEndStream();
        var call = new GrpcWebCallImpl(stream, stream.request(), connection, GrpcWebDispatch.Mode.TEXT);
        var ran = new AtomicBoolean();

        GrpcWebCallImpl.run(call, _ -> ran.set(true));

        assertFalse(ran.get(), "the handler never runs");
        assertEquals(0, budget.held(), "what the text body was charged goes back");
    }

    private static Http2Stream openStream() {
        var stream = new Http2Stream(1, 65_535, 65_535);
        stream.open();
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
}
