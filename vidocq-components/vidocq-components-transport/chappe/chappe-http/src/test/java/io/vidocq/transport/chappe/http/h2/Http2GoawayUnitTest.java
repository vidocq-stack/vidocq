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

import java.util.List;

import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.testsupport.h2.H2Wire;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The peer's GOAWAY, on the connection alone (BUG-20261209-114): {@code NO_ERROR} keeps the connection reading, an
 * error code ends it, a GOAWAY on a stream is a connection error, and each GOAWAY after the first is a frame that
 * serves no request. The socket-level tests are {@code Http2ClientGoawayTest} and {@code Http2ControlFrameFloodTest}
 * in {@code chappe-tests}.
 */
@Timeout(60)
class Http2GoawayUnitTest {

    private static final byte[] PING = frame(TYPE_PING, 0, 0, new byte[8]);

    private static List<Frame> exchange(byte[]... frames) {
        return H2Wire.exchange(_ -> Response.ok(), 0, frames);
    }

    private static boolean pingAcknowledged(List<Frame> frames) {
        return frames.stream().anyMatch(f -> f.type() == TYPE_PING && (f.flags() & FLAG_ACK) != 0);
    }

    @Test
    void aGoawayWithoutErrorKeepsTheConnectionReading() {
        var frames = exchange(goaway(0, 0), goaway(0, 0), PING);
        assertTrue(pingAcknowledged(frames), "the PING after the GOAWAY frames is read");
        assertNull(first(frames, TYPE_GOAWAY), "no GOAWAY of the server");
    }

    @Test
    void aStreamInFlightIsAnsweredAfterAGoawayWithoutError() {
        var frames = H2Wire.exchange(_ -> Response.ok("held"), 1, headers(1, true, get()), goaway(0, 0));
        assertEquals("200", status(frames, 1));
    }

    @Test
    void aGoawayWithAnErrorEndsTheConnection() {
        var frames = exchange(goaway(0, Http2ErrorCode.PROTOCOL_ERROR.code()), PING);
        assertFalse(pingAcknowledged(frames), "nothing is read after it");
        assertNull(first(frames, TYPE_GOAWAY), "no GOAWAY of the server");
    }

    @Test
    void aGoawayOnAStreamIsAConnectionError() {
        var frames = exchange(goaway(1, 0), PING);
        assertFalse(pingAcknowledged(frames));
        assertEquals(
                Http2ErrorCode.PROTOCOL_ERROR.code(), first(frames, TYPE_GOAWAY).errorCode());
    }

    @Test
    void goawaysPastTheBudgetOfFramesThatServeNoRequestEndTheConnection() {
        // The first is free; a hundred past the burst leave a second of refill to spare on a slow machine.
        var flood = new byte[Http2Connection.CONTROL_FRAME_BURST + 100][];
        for (int i = 0; i < flood.length; i++) flood[i] = goaway(0, 0);
        var frames = exchange(flood);
        assertEquals(
                Http2ErrorCode.ENHANCE_YOUR_CALM.code(),
                first(frames, TYPE_GOAWAY).errorCode());
    }
}
