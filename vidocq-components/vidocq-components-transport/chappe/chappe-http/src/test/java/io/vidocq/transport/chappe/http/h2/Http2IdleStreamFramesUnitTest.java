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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code RST_STREAM} and {@code WINDOW_UPDATE} name a stream the peer opened. On stream 0, {@code RST_STREAM} is a
 * connection error PROTOCOL_ERROR (RFC 9113 §6.4); on a stream never opened, an idle one, either frame is a
 * connection error PROTOCOL_ERROR (§5.1). Both were ignored (BUG-20261211-01). On a closed stream they still are:
 * the peer may have sent them before it saw the stream end (§5.1).
 */
@Timeout(60)
class Http2IdleStreamFramesUnitTest {

    private static final int TYPE_WINDOW_UPDATE = 0x8;

    private static byte[] rstStream(int streamId) {
        return frame(
                TYPE_RST_STREAM,
                0,
                streamId,
                ByteBuffer.allocate(4).putInt(Http2ErrorCode.CANCEL.code()).array());
    }

    private static byte[] windowUpdate(int streamId) {
        return frame(
                TYPE_WINDOW_UPDATE,
                0,
                streamId,
                ByteBuffer.allocate(4).putInt(1024).array());
    }

    @Test
    void aRstStreamOnStreamZeroEndsTheConnection() {
        assertGoaway(exchange(_ -> Response.ok(), 0, rstStream(0)), Http2ErrorCode.PROTOCOL_ERROR);
    }

    /** Stream 1 and 3 were never opened; stream 2, even, is one only the server could open, and it opens none. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void aRstStreamOnAnIdleStreamEndsTheConnection(int streamId) {
        assertGoaway(exchange(_ -> Response.ok(), 0, rstStream(streamId)), Http2ErrorCode.PROTOCOL_ERROR);
    }

    @Test
    void aRstStreamOnAStreamPastTheLastOpenedEndsTheConnection() {
        var frames = exchange(_ -> Response.ok(), 1, headers(1, true, get()), rstStream(5));

        assertGoaway(frames, Http2ErrorCode.PROTOCOL_ERROR);
    }

    @Test
    void aRstStreamOnAStreamOpenedBeforeDoesNotEndTheConnection() {
        var frames = exchange(_ -> Response.ok(), 2, headers(1, true, get()), rstStream(1), headers(3, true, get()));

        assertEquals("200", status(frames, 3), "the next stream is served");
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aWindowUpdateOnAnIdleStreamEndsTheConnection(int streamId) {
        assertGoaway(exchange(_ -> Response.ok(), 0, windowUpdate(streamId)), Http2ErrorCode.PROTOCOL_ERROR);
    }

    @Test
    void aWindowUpdateOnAStreamOpenedBeforeDoesNotEndTheConnection() {
        var frames = exchange(_ -> Response.ok(), 2, headers(1, true, get()), windowUpdate(1), headers(3, true, get()));

        assertEquals("200", status(frames, 3), "the next stream is served");
        assertNull(first(frames, TYPE_GOAWAY), "the connection goes on");
    }

    @Test
    void aWindowUpdateOnTheConnectionIsServed() {
        var frames = exchange(_ -> Response.ok(), 1, windowUpdate(0), headers(1, true, get()));

        assertEquals("200", status(frames, 1));
        assertNull(first(frames, TYPE_GOAWAY));
    }

    private static void assertGoaway(List<Frame> frames, Http2ErrorCode error) {
        Frame goaway = first(frames, TYPE_GOAWAY);
        assertNotNull(goaway, "the connection ends with GOAWAY");
        assertEquals(error.code(), goaway.errorCode());
    }
}
