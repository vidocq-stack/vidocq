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

import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.dataHolding;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.endOf;
import static io.vidocq.transport.chappe.testsupport.h2.H2Peer.grpcStatus;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.ServerConfig;
import io.vidocq.transport.chappe.grpc.GrpcHandler;
import io.vidocq.transport.chappe.testsupport.h2.H2Peer;
import io.vidocq.transport.chappe.testsupport.h2.H2Wire;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A gRPC or gRPC-Web call that outlives its {@code grpc-timeout} ends on the wire with DEADLINE_EXCEEDED, and its
 * stream stays known to the connection: the trailers or DATA its client sent before it saw the end are ignored, never
 * a connection error that would end every other stream of the connection (BUG-20261213-09).
 */
@Timeout(60)
class Http2GrpcDeadlineTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String DEADLINE_EXCEEDED = "4";

    @Test
    void aGrpcWebCallPastItsDeadlineEndsDeadlineExceededAndItsLateTrailersAreIgnored() throws Exception {
        var handlerDone = new CountDownLatch(1);
        Handler router = _ -> new GrpcWebDispatch(receiveOne(handlerDone), GrpcWebDispatch.Mode.BINARY);
        try (var peer = new H2Peer(router, ServerConfig.DEFAULT)) {
            peer.send(H2Peer.windowUpdate(0, 1 << 20));
            peer.send(call(1, "application/grpc-web", false, "grpc-timeout", "100m"));

            assertNotNull(
                    peer.await(dataHolding(1, "grpc-status:" + DEADLINE_EXCEEDED), WAIT),
                    "the call should end DEADLINE_EXCEEDED on the wire");
            assertLateFramesAreIgnored(peer, handlerDone, "application/grpc-web");
        }
    }

    @Test
    void aGrpcCallPastItsDeadlineEndsDeadlineExceededAndItsLateTrailersAreIgnored() throws Exception {
        var handlerDone = new CountDownLatch(1);
        Handler router = _ -> new GrpcDispatch(receiveOne(handlerDone));
        try (var peer = new H2Peer(router, ServerConfig.DEFAULT)) {
            peer.send(H2Peer.windowUpdate(0, 1 << 20));
            peer.send(call(1, "application/grpc", false, "grpc-timeout", "100m"));

            assertNotNull(
                    peer.await(grpcStatus(1, DEADLINE_EXCEEDED), WAIT),
                    "the call should end DEADLINE_EXCEEDED on the wire");
            assertLateFramesAreIgnored(peer, handlerDone, "application/grpc");
        }
    }

    /**
     * The client's trailers and a DATA frame on stream 1, sent once its handler ended, leave the connection open: a
     * next call on stream 3 is served.
     */
    private static void assertLateFramesAreIgnored(H2Peer peer, CountDownLatch handlerDone, String contentType)
            throws Exception {
        assertTrue(handlerDone.await(WAIT.toSeconds(), TimeUnit.SECONDS), "the handler should end");
        // the client did not end its request: the server stops it, and remembers the stream from then on
        assertNotNull(peer.await(H2Peer.reset(1), WAIT), "the stream should be reset once its status is out");

        peer.send(H2Peer.data(1, 5, false));
        peer.send(H2Wire.headers(1, true, H2Wire.block("x-client-trailer", "late")));
        peer.send(call(3, contentType, false));
        peer.send(H2Peer.data(3, 5, true));

        assertNotNull(peer.await(endOf(3), WAIT), "the next call should be served");
        assertNull(peer.await(goaway(), Duration.ZERO), "the connection should stay open");
    }

    /** A handler that waits for a message, then returns; {@code done} once it ended. */
    private static GrpcHandler receiveOne(CountDownLatch done) {
        return call -> {
            try {
                var _ = call.receive();
            } finally {
                done.countDown();
            }
        };
    }

    private static byte[] call(int streamId, String contentType, boolean endStream, String... extra) {
        String[] fields = new String[2 + extra.length];
        fields[0] = "content-type";
        fields[1] = contentType;
        System.arraycopy(extra, 0, fields, 2, extra.length);
        return H2Wire.headers(streamId, endStream, H2Wire.request("POST", "http", "localhost", fields));
    }

    private static Predicate<H2Peer.Frame> goaway() {
        return f -> f.type() == H2Peer.TYPE_GOAWAY;
    }
}
