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
package io.vidocq.chappe.http.h2;

import static io.vidocq.chappe.http.h2.H2Wire.*;
import static org.junit.jupiter.api.Assertions.*;

import io.vidocq.chappe.api.Response;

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
