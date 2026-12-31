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
import java.util.List;

import io.vidocq.transport.chappe.api.Handler;
import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A {@code WINDOW_UPDATE} with an increment of 0 is a stream error PROTOCOL_ERROR on a stream, and a connection error
 * only on stream 0, the connection's window (RFC 9113 §6.9). Both ended the connection (BUG-20261211-11).
 */
@Timeout(60)
class Http2ZeroWindowUpdateUnitTest {

    private static final int TYPE_WINDOW_UPDATE = 0x8;

    /** A handler that reads the whole request body: it ends once the stream ends or is reset. */
    private static final Handler READS_BODY = request -> {
        request.body().asInputStream().readAllBytes();
        return Response.ok();
    };

    private static byte[] zeroWindowUpdate(int streamId) {
        return frame(
                TYPE_WINDOW_UPDATE,
                0,
                streamId,
                ByteBuffer.allocate(4).putInt(0).array());
    }

    private static byte[] emptyData(int streamId) {
        return frame(TYPE_DATA, FLAG_END_STREAM, streamId, new byte[0]);
    }

    @Test
    void aZeroIncrementOnTheConnectionEndsIt() {
        Frame goaway = first(exchange(_ -> Response.ok(), 0, zeroWindowUpdate(0)), TYPE_GOAWAY);

        assertNotNull(goaway, "the connection ends with GOAWAY");
        assertEquals(Http2ErrorCode.PROTOCOL_ERROR.code(), goaway.errorCode());
    }

    @Test
    void aZeroIncrementOnAnOpenStreamResetsThatStreamOnly() {
        var frames = exchange(READS_BODY, 2, headers(1, false, get()), zeroWindowUpdate(1), headers(3, true, get()));

        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
        assertReset(frames, 1);
        assertEquals("200", status(frames, 3), "the next stream is served");
    }

    @Test
    void aZeroIncrementOnAStreamWhoseRequestEndedResetsThatStreamOnly() {
        var frames = exchange(
                READS_BODY, 2, headers(1, false, get()), emptyData(1), zeroWindowUpdate(1), headers(3, true, get()));

        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
        assertReset(frames, 1);
        assertEquals("200", status(frames, 3), "the next stream is served");
    }

    /** A zero increment serves no request: a flood of them on a closed stream ends the connection. */
    @Test
    void aFloodOfZeroIncrementsOnAClosedStreamEndsTheConnection() {
        var flood = new byte[Http2Connection.CONTROL_FRAME_BURST + 100][];
        flood[0] = headers(1, true, get());
        for (int i = 1; i < flood.length; i++) flood[i] = zeroWindowUpdate(1);

        Frame goaway = first(exchange(_ -> Response.ok(), 1, flood), TYPE_GOAWAY);

        assertNotNull(goaway, "the connection ends with GOAWAY");
        assertEquals(Http2ErrorCode.ENHANCE_YOUR_CALM.code(), goaway.errorCode());
    }

    private static void assertReset(List<Frame> frames, int streamId) {
        Frame reset = frames.stream()
                .filter(f -> f.type() == TYPE_RST_STREAM && f.streamId() == streamId)
                .findFirst()
                .orElse(null);
        assertNotNull(reset, "stream " + streamId + " is reset");
        assertEquals(Http2ErrorCode.PROTOCOL_ERROR.code(), reset.errorCode());
    }
}
