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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;

/**
 * A frame too small to hold the data its flags make mandatory ends the read with
 * {@code FRAME_SIZE_ERROR} (RFC 9113 §4.2: a frame "too small to contain mandatory frame data" is a
 * frame size error), not with a read past the frame: a {@code BufferUnderflowException} that logs a
 * {@code WARNING} for every frame a client chooses (log flooding), or a PRIORITY frame silently
 * skipped whatever its length (BUG-20261206-01).
 */
class Http2ShortFrameTest {

    private static final int MAX_FRAME_SIZE = 16_384;

    @Test
    void aPaddedDataOfLengthZeroIsAFrameSizeError() {
        // DATA, PADDED, length 0: the pad-length byte is mandatory frame data (RFC 9113 §6.1).
        byte[] wire = {0x00, 0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x01};
        var reader = new Http2FrameReader(ByteBuffer.allocate(1_024).flip(), FrameChannels.finite(wire));

        var error = assertThrows(Http2ConnectionException.class, () -> reader.readFrame(MAX_FRAME_SIZE));
        assertEquals(Http2ErrorCode.FRAME_SIZE_ERROR, error.errorCode());
    }

    @Test
    void aPaddedAndPrioritizedHeadersFrameShorterThanItsMandatoryDataIsAFrameSizeError() {
        // HEADERS, PADDED + PRIORITY, length 5: the pad byte (1) and the priority data (5) need 6.
        byte[] wire = {0x00, 0x00, 0x05, 0x01, 0x28, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00};
        var reader = new Http2FrameReader(ByteBuffer.allocate(1_024).flip(), FrameChannels.finite(wire));

        var error = assertThrows(Http2ConnectionException.class, () -> reader.readFrame(MAX_FRAME_SIZE));
        assertEquals(Http2ErrorCode.FRAME_SIZE_ERROR, error.errorCode());
    }

    @Test
    void aPrioritizedHeadersFrameOfLengthFourIsAFrameSizeError() {
        // HEADERS, PRIORITY, length 4: the stream dependency (4) and the weight (1) need 5.
        byte[] wire = {0x00, 0x00, 0x04, 0x01, 0x20, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00};
        var reader = new Http2FrameReader(ByteBuffer.allocate(1_024).flip(), FrameChannels.finite(wire));

        var error = assertThrows(Http2ConnectionException.class, () -> reader.readFrame(MAX_FRAME_SIZE));
        assertEquals(Http2ErrorCode.FRAME_SIZE_ERROR, error.errorCode());
    }

    @Test
    void aPriorityFrameOfAnotherLengthThanFiveIsAFrameSizeError() {
        // RFC 9113 §6.3: a PRIORITY frame with a length other than 5 is an error of FRAME_SIZE_ERROR.
        byte[] wire = {0x00, 0x00, 0x03, 0x02, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00};
        var reader = new Http2FrameReader(ByteBuffer.allocate(1_024).flip(), FrameChannels.finite(wire));

        var error = assertThrows(Http2ConnectionException.class, () -> reader.readFrame(MAX_FRAME_SIZE));
        assertEquals(Http2ErrorCode.FRAME_SIZE_ERROR, error.errorCode());
    }

    @Test
    void aPriorityFrameOfLengthFiveIsSkipped() throws IOException {
        // The deprecated PRIORITY (RFC 9113 §5.3.2) is skipped, whatever its content: length 5 is its only legal form.
        byte[] wire = {0x00, 0x00, 0x05, 0x02, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x03, 0x0F};
        var reader = new Http2FrameReader(ByteBuffer.allocate(1_024).flip(), FrameChannels.finite(wire));

        assertNull(reader.readFrame(MAX_FRAME_SIZE));
    }

    @Test
    void aPadLengthThatExceedsThePayloadStaysAProtocolError() {
        // DATA, PADDED, length 2, pad byte 3: the frame is long enough for its pad-length byte, the
        // pad claims more than the payload holds — a PROTOCOL_ERROR, not a frame size error (§6.1).
        byte[] wire = {0x00, 0x00, 0x02, 0x00, 0x08, 0x00, 0x00, 0x00, 0x01, 0x03, 0x00};
        var reader = new Http2FrameReader(ByteBuffer.allocate(1_024).flip(), FrameChannels.finite(wire));

        var error = assertThrows(Http2ConnectionException.class, () -> reader.readFrame(MAX_FRAME_SIZE));
        assertEquals(Http2ErrorCode.PROTOCOL_ERROR, error.errorCode());
    }
}
