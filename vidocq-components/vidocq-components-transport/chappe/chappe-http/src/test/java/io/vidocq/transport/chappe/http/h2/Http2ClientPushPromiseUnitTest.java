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
 * A client cannot push: a server treats the receipt of a {@code PUSH_PROMISE} frame as a connection error
 * PROTOCOL_ERROR (RFC 9113 §8.4, §6.6). It was read as a frame of an unknown type, and ignored (BUG-20261211-04).
 */
@Timeout(60)
class Http2ClientPushPromiseUnitTest {

    private static final int TYPE_PUSH_PROMISE = 0x5;

    /** A PUSH_PROMISE on {@code streamId} that promises stream 2 with the header block of a GET. */
    private static byte[] pushPromise(int streamId) {
        byte[] block = get();
        byte[] payload =
                ByteBuffer.allocate(4 + block.length).putInt(2).put(block).array();
        return frame(TYPE_PUSH_PROMISE, FLAG_END_HEADERS, streamId, payload);
    }

    @Test
    void aPushPromiseOnAnOpenStreamEndsTheConnection() {
        var frames = exchange(
                request -> {
                    request.body().asInputStream().readAllBytes(); // fails once the connection ends
                    return Response.ok();
                },
                1,
                headers(1, false, get()),
                pushPromise(1));

        assertGoaway(frames, Http2ErrorCode.PROTOCOL_ERROR);
    }

    @Test
    void aPushPromiseOnAnIdleStreamEndsTheConnection() {
        assertGoaway(exchange(_ -> Response.ok(), 0, pushPromise(1)), Http2ErrorCode.PROTOCOL_ERROR);
    }

    @Test
    void aPushPromiseOnStreamZeroEndsTheConnection() {
        assertGoaway(exchange(_ -> Response.ok(), 0, pushPromise(0)), Http2ErrorCode.PROTOCOL_ERROR);
    }

    private static void assertGoaway(List<Frame> frames, Http2ErrorCode error) {
        Frame goaway = first(frames, TYPE_GOAWAY);
        assertNotNull(goaway, "the connection ends with GOAWAY");
        assertEquals(error.code(), goaway.errorCode());
    }
}
