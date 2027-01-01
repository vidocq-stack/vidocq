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
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.http.ConnectionInfo;
import io.vidocq.transport.chappe.http.h2.Http2Connection;
import io.vidocq.transport.chappe.http.h2.Http2Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The bytes of a message being received, or of a gRPC-Web text body, count against the budgets of the connection and of
 * the server, and the wait for a message whose prefix arrived has a progress bound (BUG-20270101-103).
 */
@Timeout(10)
class GrpcMessageBoundsTest {

    private static final int SIZE = 100_000;

    @Test
    void aMessageBeingReceivedIsChargedAndGivenBack() throws Exception {
        var budget = new GrpcInflateBudget(SIZE);
        var connection = connection(ServerConfig.DEFAULT.readTimeout());
        connection.attachment(GrpcInflateBudget.class, () -> budget);
        var stream = openStream();
        stream.offerData(ByteBuffer.wrap(GrpcFrameWriter.encode(new byte[SIZE], false)));
        var call = new GrpcCallImpl(stream, stream.request(), connection);

        assertEquals(SIZE, call.receive().length);
        assertEquals(0, budget.held(), "received: the handler's message is not counted, as before");
    }

    @Test
    void aMessageThatDoesNotFitInWhatIsLeftEndsTheCallWithResourceExhausted() {
        var budget = new GrpcInflateBudget(SIZE - 1);
        var connection = connection(ServerConfig.DEFAULT.readTimeout());
        connection.attachment(GrpcInflateBudget.class, () -> budget);
        var stream = openStream();
        stream.offerData(ByteBuffer.wrap(GrpcFrameWriter.encode(new byte[SIZE], false)));
        var call = new GrpcCallImpl(stream, stream.request(), connection);

        var refusal = assertThrows(GrpcMessageTooLargeException.class, call::receive);

        assertTrue(refusal.getMessage().contains("being received"), refusal.getMessage());
        assertEquals(0, budget.held(), "a refused message holds nothing");
    }

    @Test
    void theBodiesOfManyCallsOfOneClientAreBoundedTogether() throws Exception {
        var server = new GrpcServerInflateBudget(2L * SIZE);
        var budget = new GrpcInflateBudget(Long.MAX_VALUE / 4, server, "a client");
        var first = new GrpcInflation(budget, GrpcFrameReader.DEFAULT_MAX_MESSAGE_SIZE);
        first.chargeBody(SIZE / 2); // a quarter of the server: the client's whole share

        assertThrows(GrpcMessageTooLargeException.class, () -> first.chargeBody(1));
        first.end();
        assertEquals(0, server.held());
    }

    @Test
    void aMessageWhoseBytesStopArrivingEndsTheCallAfterTheReadTimeout() {
        var connection = connection(Duration.ofMillis(300));
        var stream = openStream();
        byte[] framed = GrpcFrameWriter.encode(new byte[5_000], false);
        stream.offerData(ByteBuffer.wrap(framed, 0, 100)); // the prefix and a part of the payload, then nothing
        var call = new GrpcCallImpl(stream, stream.request(), connection);

        long start = System.nanoTime();
        var failure = assertThrows(SocketTimeoutException.class, call::receive);

        assertTrue((System.nanoTime() - start) / 1_000_000 >= 250, failure.getMessage());
        assertTrue(stream.endedByIdleTimeout(failure), "the call ends UNAVAILABLE, as an idle one does");
    }

    @Test
    void aMessageThatKeepsArrivingIsNotCut() throws Exception {
        var connection = connection(Duration.ofMillis(300));
        var stream = openStream();
        byte[] framed = GrpcFrameWriter.encode(new byte[5_000], false);
        stream.offerData(ByteBuffer.wrap(framed, 0, 100));
        var call = new GrpcCallImpl(stream, stream.request(), connection);
        var feeder = Thread.ofVirtual().start(() -> {
            try {
                for (int at = 100; at < framed.length; at += 1_024) {
                    Thread.sleep(150); // NOSONAR java:S2925 - the pace is the scenario: 1 KiB within each timeout
                    stream.offerData(ByteBuffer.wrap(framed, at, Math.min(1_024, framed.length - at)));
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        assertEquals(5_000, call.receive().length);
        feeder.join();
    }

    @Test
    void theWaitBetweenTwoMessagesIsNotBoundedByTheReadTimeout() throws Exception {
        var connection = connection(Duration.ofMillis(100));
        var stream = openStream();
        var call = new GrpcCallImpl(stream, stream.request(), connection);
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(400); // NOSONAR java:S2925 - a pause between messages, longer than the read timeout
                stream.offerData(ByteBuffer.wrap(GrpcFrameWriter.encode(new byte[10], false)));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        assertEquals(10, call.receive().length);
    }

    /** A text body is read whole: it is charged as it is read, and refused past what is left, before the handler runs. */
    @Test
    void aTextBodyPastWhatIsLeftEndsTheCallBeforeTheHandlerRuns() throws Exception {
        var budget = new GrpcInflateBudget(SIZE);
        var connection = connection(ServerConfig.DEFAULT.readTimeout());
        connection.attachment(GrpcInflateBudget.class, () -> budget);
        var stream = openStream();
        byte[] text = Base64.getEncoder().encode(GrpcFrameWriter.encode(new byte[SIZE], false));
        stream.offerData(ByteBuffer.wrap(text));
        stream.signalEndStream();
        var call = new GrpcWebCallImpl(stream, stream.request(), connection, GrpcWebDispatch.Mode.TEXT);
        var ran = new AtomicBoolean();

        GrpcWebCallImpl.run(call, _ -> ran.set(true));

        assertFalse(ran.get());
        assertEquals(0, budget.held(), "what was read before the refusal goes back");
    }

    @Test
    void aTextBodyIsChargedUntilTheCallEnds() throws Exception {
        var budget = new GrpcInflateBudget(10L * SIZE);
        var connection = connection(ServerConfig.DEFAULT.readTimeout());
        connection.attachment(GrpcInflateBudget.class, () -> budget);
        var stream = openStream();
        byte[] text = Base64.getEncoder().encode(GrpcFrameWriter.encode(new byte[1_000], false));
        stream.offerData(ByteBuffer.wrap(text));
        stream.signalEndStream();
        var call = new GrpcWebCallImpl(stream, stream.request(), connection, GrpcWebDispatch.Mode.TEXT);
        var during = new AtomicLong(-1);

        GrpcWebCallImpl.run(call, c -> {
            assertEquals(1_000, c.receive().length);
            during.set(budget.held());
        });

        assertEquals(text.length, during.get(), "the whole body stays charged while the handler runs");
        assertEquals(0, budget.held());
    }

    private static Http2Stream openStream() {
        var stream = new Http2Stream(1, 65_535, 65_535);
        stream.open();
        return stream;
    }

    private static Http2Connection connection(Duration readTimeout) {
        var d = ServerConfig.DEFAULT;
        var config = new ServerConfig(
                d.host(),
                d.port(),
                d.backlog(),
                readTimeout,
                d.writeTimeout(),
                d.idleTimeout(),
                d.maxRequestSize(),
                d.maxHeaderSize(),
                d.maxDrainSize(),
                d.sslContext(),
                d.clientAuth(),
                d.alpnProtocols(),
                d.shutdownGracePeriod(),
                d.exposeBuildInfo());
        return new Http2Connection(
                Channels.newChannel(new ByteArrayInputStream(new byte[0])),
                Channels.newChannel(new ByteArrayOutputStream()),
                new ConnectionInfo(0, null, null, null),
                _ -> Response.ok("unused"),
                config,
                ByteBuffer.allocate(0));
    }
}
