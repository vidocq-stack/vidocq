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

import io.vidocq.transport.chappe.api.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A PRIORITY frame carries nothing Chappe uses (RFC 9113 §5.3.2), but its frame rules still hold (§6.3): on stream 0
 * it is a connection error PROTOCOL_ERROR (BUG-20261210-41), of a length other than 5 a stream error FRAME_SIZE_ERROR
 * (BUG-20261210-42), and between a HEADERS frame and its CONTINUATION a connection error PROTOCOL_ERROR (§6.10,
 * BUG-20261210-43). Each was read and skipped. A valid one serves no request: it counts against the budget of such
 * frames (BUG-20261210-141).
 */
@Timeout(60)
class Http2PriorityFrameUnitTest {

    private static final int TYPE_PRIORITY = 0x2;
    private static final int TYPE_CONTINUATION = 0x9;

    /** A PRIORITY payload of 5 bytes: no exclusive bit, a dependency on stream 0, weight 16. */
    private static byte[] priority(int streamId) {
        return frame(
                TYPE_PRIORITY,
                0,
                streamId,
                ByteBuffer.allocate(5).putInt(0).put((byte) 15).array());
    }

    private static byte[] priorityOfLength(int streamId, int length) {
        return frame(TYPE_PRIORITY, 0, streamId, new byte[length]);
    }

    @Test
    void aPriorityFrameOnAStreamIsIgnored() {
        var frames = exchange(_ -> Response.ok(), 1, priority(1), headers(1, true, get()), priority(1));

        assertEquals("200", status(frames, 1));
        assertNull(first(frames, TYPE_RST_STREAM));
        assertNull(first(frames, TYPE_GOAWAY));
    }

    @Test
    void priorityFramesPastTheBudgetOfFramesThatServeNoRequestEndTheConnection() {
        // Valid frames of 5 bytes on idle streams, each read and dropped; a hundred past the burst leave a second of
        // refill to spare on a slow machine (BUG-20261210-141).
        var flood = new byte[Http2Connection.CONTROL_FRAME_BURST + 100][];
        for (int i = 0; i < flood.length; i++) flood[i] = priority(2 * i + 1);
        var frames = exchange(_ -> Response.ok(), 0, flood);

        assertGoaway(frames, Http2ErrorCode.ENHANCE_YOUR_CALM);
    }

    @Test
    void aPriorityFrameOnStreamZeroEndsTheConnection() {
        var frames = exchange(_ -> Response.ok(), 0, priority(0));

        assertGoaway(frames, Http2ErrorCode.PROTOCOL_ERROR);
    }

    @Test
    void aPriorityFrameOfAnotherLengthOnStreamZeroEndsTheConnectionWithProtocolError() {
        var frames = exchange(_ -> Response.ok(), 0, priorityOfLength(0, 4));

        assertGoaway(frames, Http2ErrorCode.PROTOCOL_ERROR);
    }

    @Test
    void aPriorityFrameOfAnotherLengthResetsAnOpenStream() {
        var frames = exchange(
                request -> {
                    request.body().asInputStream().readAllBytes(); // fails once the stream is reset
                    return Response.ok();
                },
                1,
                headers(1, false, get()),
                priorityOfLength(1, 4));

        assertReset(frames, 1, Http2ErrorCode.FRAME_SIZE_ERROR);
        assertNull(status(frames, 1), "no response on the reset stream");
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }

    @Test
    void aPriorityFrameOfAnotherLengthOnAClosedStreamResetsIt() {
        // A request without :path is malformed: its stream is reset and closed on the connection thread at once.
        byte[] malformed = block(":method", "GET", ":scheme", "http", ":authority", "localhost");
        var frames = exchange(
                _ -> Response.ok(), 1, headers(1, true, malformed), priorityOfLength(1, 6), headers(3, true, get()));

        assertReset(frames, 1, Http2ErrorCode.FRAME_SIZE_ERROR);
        assertEquals("200", status(frames, 3), "the next stream is served");
        assertNull(first(frames, TYPE_GOAWAY));
    }

    @Test
    void aPriorityFrameOfAnotherLengthOnAnIdleStreamEndsTheConnection() {
        var frames = exchange(_ -> Response.ok(), 0, priorityOfLength(5, 0));

        assertGoaway(frames, Http2ErrorCode.FRAME_SIZE_ERROR);
    }

    @Test
    void aPriorityFrameInsideAHeaderBlockEndsTheConnection() {
        byte[] head = get();
        byte[] start = new byte[head.length / 2];
        byte[] rest = new byte[head.length - start.length];
        System.arraycopy(head, 0, start, 0, start.length);
        System.arraycopy(head, start.length, rest, 0, rest.length);
        var frames = exchange(
                _ -> Response.ok(),
                0,
                frame(TYPE_HEADERS, FLAG_END_STREAM, 1, start),
                priority(1),
                frame(TYPE_CONTINUATION, FLAG_END_HEADERS, 1, rest));

        assertGoaway(frames, Http2ErrorCode.PROTOCOL_ERROR);
        assertNull(status(frames, 1));
    }

    private static final int FLAG_PRIORITY = 0x20;

    /** A PRIORITY payload of 5 bytes that makes {@code streamId} depend on {@code dependency}, weight 16. */
    private static byte[] priority(int streamId, int dependency) {
        return frame(
                TYPE_PRIORITY,
                0,
                streamId,
                ByteBuffer.allocate(5).putInt(dependency).put((byte) 15).array());
    }

    /** A HEADERS frame of one block with the PRIORITY flag: its stream depends on {@code dependency}. */
    private static byte[] headersDependingOn(int streamId, int dependency, byte[] block) {
        byte[] payload = ByteBuffer.allocate(5 + block.length)
                .putInt(dependency)
                .put((byte) 15)
                .put(block)
                .array();
        return frame(TYPE_HEADERS, FLAG_END_HEADERS | FLAG_END_STREAM | FLAG_PRIORITY, streamId, payload);
    }

    /**
     * A stream cannot depend on itself (RFC 9113 §5.3.1): a stream error PROTOCOL_ERROR. On a stream never opened it
     * ends the connection, as RST_STREAM may not be sent on an idle stream (§6.4, §5.4.1). It was ignored
     * (BUG-20261211-02).
     */
    @Test
    void aPriorityFrameThatMakesAnIdleStreamDependOnItselfEndsTheConnection() {
        var frames = exchange(_ -> Response.ok(), 0, priority(1, 1));

        assertGoaway(frames, Http2ErrorCode.PROTOCOL_ERROR);
    }

    @Test
    void aPriorityFrameThatMakesAnOpenStreamDependOnItselfResetsIt() {
        var frames = exchange(
                request -> {
                    request.body().asInputStream().readAllBytes(); // fails once the stream is reset
                    return Response.ok();
                },
                1,
                headers(1, false, get()),
                priority(1, 1));

        assertReset(frames, 1, Http2ErrorCode.PROTOCOL_ERROR);
        assertNull(status(frames, 1), "no response on the reset stream");
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }

    @Test
    void aPriorityFrameThatMakesAClosedStreamDependOnItselfResetsIt() {
        // A request without :path is malformed: its stream is reset and closed on the connection thread at once.
        byte[] malformed = block(":method", "GET", ":scheme", "http", ":authority", "localhost");
        var frames =
                exchange(_ -> Response.ok(), 1, headers(1, true, malformed), priority(1, 1), headers(3, true, get()));

        assertEquals(2, resets(frames, 1, Http2ErrorCode.PROTOCOL_ERROR), "the malformed request, then the PRIORITY");
        assertEquals("200", status(frames, 3), "the next stream is served");
        assertNull(first(frames, TYPE_GOAWAY));
    }

    @Test
    void aHeadersFrameThatMakesItsStreamDependOnItselfResetsIt() {
        var frames = exchange(_ -> Response.ok(), 1, headersDependingOn(1, 1, get()), headers(3, true, get()));

        assertReset(frames, 1, Http2ErrorCode.PROTOCOL_ERROR);
        assertNull(status(frames, 1), "the request is not served");
        assertEquals("200", status(frames, 3), "the next stream is served");
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }

    @Test
    void aHeadersFrameThatMakesItsStreamDependOnAnotherIsServed() {
        var frames = exchange(_ -> Response.ok(), 1, headersDependingOn(1, 0, get()));

        assertEquals("200", status(frames, 1));
        assertNull(first(frames, TYPE_RST_STREAM));
    }

    private static int resets(List<Frame> frames, int streamId, Http2ErrorCode error) {
        int resets = 0;
        for (Frame f : frames) {
            if (f.type() == TYPE_RST_STREAM && f.streamId() == streamId && f.errorCode() == error.code()) resets++;
        }
        return resets;
    }

    private static void assertGoaway(List<Frame> frames, Http2ErrorCode error) {
        Frame goaway = first(frames, TYPE_GOAWAY);
        assertNotNull(goaway, "the connection ends with GOAWAY");
        assertEquals(error.code(), goaway.errorCode());
    }

    /** Stream {@code streamId} is reset with {@code error}, maybe after a reset of another error. */
    private static void assertReset(List<Frame> frames, int streamId, Http2ErrorCode error) {
        for (Frame f : frames) {
            if (f.type() == TYPE_RST_STREAM && f.streamId() == streamId && f.errorCode() == error.code()) return;
        }
        fail("stream " + streamId + " is reset with " + error + ": " + frames);
    }
}
