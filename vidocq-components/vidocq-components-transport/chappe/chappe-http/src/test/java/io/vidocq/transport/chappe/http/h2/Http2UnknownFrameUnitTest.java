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
import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A frame of an unknown type is ignored (RFC 9113 §4.1, §5.5), so that the protocol can be extended, but it serves no
 * request: it counts as a frame that serves no request, as a {@code PRIORITY} frame does (BUG-20261210-141), or a
 * flood of them costs the server a read each without any bound (BUG-20261211-12).
 */
@Timeout(60)
class Http2UnknownFrameUnitTest {

    private static final int TYPE_UNKNOWN = 0xFA;
    private static final int TYPE_PRIORITY_UPDATE = 0x10;

    /**
     * A client of RFC 9218 sends a {@code PRIORITY_UPDATE} (type {@code 0x10}, unknown to Chappe) with each request:
     * each stream it opens gives back the frame its priority costs, so that a long connection of such requests is
     * served whole, past the burst of the budget (BUG-20261211-51).
     */
    @Test
    void aPriorityUpdateWithEachRequestIsServedPastTheBudget() {
        int requests = Http2Connection.CONTROL_FRAME_BURST + 500;

        var wire = served(requests, 1);

        assertNull(first(wire, TYPE_GOAWAY), "the connection goes on");
        assertEquals("200", status(wire, 2 * requests - 1), "the last request is served");
    }

    /** A stream gives back one frame: two of them with each request still exhaust the budget. */
    @Test
    void moreThanOneFrameOfAnUnknownTypePerRequestStillEndsTheConnection() {
        Frame goaway = first(served(Http2Connection.CONTROL_FRAME_BURST + 500, 2), TYPE_GOAWAY);

        assertNotNull(goaway, "the connection ends with GOAWAY");
        assertEquals(Http2ErrorCode.ENHANCE_YOUR_CALM.code(), goaway.errorCode());
    }

    /**
     * {@code requests} requests, each after {@code perRequest} {@code PRIORITY_UPDATE} frames, served one at a time:
     * the handler runs on the thread of the connection, so no stream is refused for the concurrency limit.
     */
    private static List<Frame> served(int requests, int perRequest) {
        var frames = new ArrayList<byte[]>();
        for (int i = 0; i < requests; i++) {
            int streamId = 2 * i + 1;
            for (int u = 0; u < perRequest; u++) frames.add(priorityUpdate(streamId));
            frames.add(headers(streamId, true, get()));
        }
        return exchange(_ -> Response.ok(), Runnable::run, new CountDownLatch(0), frames.toArray(byte[][]::new));
    }

    /** A {@code PRIORITY_UPDATE} on stream 0 (RFC 9218 §7.1) for {@code streamId}, urgency 3. */
    private static byte[] priorityUpdate(int streamId) {
        byte[] field = "u=3".getBytes(StandardCharsets.US_ASCII);
        byte[] payload = ByteBuffer.allocate(4 + field.length)
                .putInt(streamId)
                .put(field)
                .array();
        return frame(TYPE_PRIORITY_UPDATE, 0, 0, payload);
    }

    private static byte[] unknown(int streamId) {
        return frame(TYPE_UNKNOWN, 0, streamId, new byte[] {1, 2, 3, 4});
    }

    @Test
    void aFewFramesOfAnUnknownTypeAreIgnored() {
        var frames = exchange(_ -> Response.ok(), 1, unknown(0), unknown(1), unknown(7), headers(1, true, get()));

        assertEquals("200", status(frames, 1), "the stream is served");
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }

    @Test
    void aFloodOfFramesOfAnUnknownTypeEndsTheConnection() {
        var flood = new byte[Http2Connection.CONTROL_FRAME_BURST + 100][];
        for (int i = 0; i < flood.length; i++) flood[i] = unknown(i % 2 == 0 ? 0 : 2 * i + 1);

        Frame goaway = first(exchange(_ -> Response.ok(), 0, flood), TYPE_GOAWAY);

        assertNotNull(goaway, "the connection ends with GOAWAY");
        assertEquals(Http2ErrorCode.ENHANCE_YOUR_CALM.code(), goaway.errorCode());
    }
}
