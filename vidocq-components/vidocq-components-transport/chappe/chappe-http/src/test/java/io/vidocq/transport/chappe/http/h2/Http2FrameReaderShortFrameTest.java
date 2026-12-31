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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;

import io.vidocq.transport.chappe.testsupport.h2.H2Wire;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * A DATA or HEADERS frame too short for its pad length field, or for the priority fields its PRIORITY flag announces,
 * is a connection error FRAME_SIZE_ERROR (RFC 9113 §4.2, §6.1, §6.2): the reader never reads those fields from the
 * frame that follows, nor past the bytes received (BUG-20261210-31).
 */
class Http2FrameReaderShortFrameTest {

    private static final int MAX_FRAME_SIZE = 16_384;

    /** A PING frame, the frame that follows the short one: its bytes must never be read as the short frame's. */
    private static final byte[] PING = {0, 0, 8, 0x6, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8};

    private static byte[] frameHeader(int length, int type, int flags, int streamId) {
        return ByteBuffer.allocate(Http2FrameReader.FRAME_HEADER_SIZE)
                .put((byte) (length >>> 16))
                .put((byte) (length >>> 8))
                .put((byte) length)
                .put((byte) type)
                .put((byte) flags)
                .putInt(streamId)
                .array();
    }

    private static Http2FrameReader reader(byte[]... chunks) {
        var bytes = new ByteArrayOutputStream();
        for (byte[] chunk : chunks) bytes.writeBytes(chunk);
        var channel = Channels.newChannel(new ByteArrayInputStream(bytes.toByteArray()));
        return new Http2FrameReader(ByteBuffer.allocate(1_024).flip(), channel);
    }

    private static Http2ErrorCode errorOf(Http2FrameReader reader) {
        return assertThrows(Http2ConnectionException.class, () -> reader.readFrame(MAX_FRAME_SIZE))
                .errorCode();
    }

    @ParameterizedTest(name = "type {0}, flags {1}, length {2}")
    @CsvSource({
        // DATA, PADDED, no pad length field
        "0, 8, 0",
        // HEADERS, PADDED, no pad length field
        "1, 12, 0",
        // HEADERS, PRIORITY, 3 of the 5 priority bytes
        "1, 36, 3",
        // HEADERS, PRIORITY, 4 of the 5 priority bytes
        "1, 36, 4",
        // HEADERS, PADDED and PRIORITY, 5 of the 6 bytes
        "1, 44, 5"
    })
    void aFrameTooShortForItsFieldsIsAFrameSizeErrorBeforeTheNextFrame(int type, int flags, int length) {
        var reader = reader(frameHeader(length, type, flags, 1), new byte[length], PING);

        assertEquals(Http2ErrorCode.FRAME_SIZE_ERROR, errorOf(reader));
    }

    @Test
    void aPaddedDataFrameOfNoByteAtTheEndOfTheInputIsAFrameSizeError() {
        // Read past the frame, it used to end in a BufferUnderflowException: a WARNING and a stack trace per frame.
        var reader = reader(frameHeader(0, Http2Frame.TYPE_DATA, Http2Frame.FLAG_PADDED, 1));

        assertEquals(Http2ErrorCode.FRAME_SIZE_ERROR, errorOf(reader));
    }

    @Test
    void theConnectionEndsWithGoawayFrameSizeError() {
        var frames = H2Wire.exchange(
                _ -> io.vidocq.transport.chappe.api.Response.ok(),
                0,
                H2Wire.frame(Http2Frame.TYPE_DATA, Http2Frame.FLAG_PADDED, 1, new byte[0]));

        var goaway = H2Wire.first(frames, H2Wire.TYPE_GOAWAY);
        assertEquals(Http2ErrorCode.FRAME_SIZE_ERROR.code(), goaway.errorCode());
    }

    @Test
    void aPriorityHeadersFrameOfFiveBytesHoldsAnEmptyBlock() throws IOException {
        int flags = Http2Frame.FLAG_PRIORITY | Http2Frame.FLAG_END_HEADERS;
        var reader = reader(frameHeader(5, Http2Frame.TYPE_HEADERS, flags, 1), new byte[] {0, 0, 0, 3, 15}, PING);

        var headers = assertInstanceOf(Http2Frame.HeadersFrame.class, reader.readFrame(MAX_FRAME_SIZE));
        assertEquals(0, headers.headerBlock().remaining());
        assertEquals(3, headers.streamDependency());
        assertEquals(16, headers.weight());
        assertInstanceOf(Http2Frame.PingFrame.class, reader.readFrame(MAX_FRAME_SIZE));
    }

    @Test
    void aPaddedDataFrameOfOneByteHoldsNoData() throws IOException {
        var reader = reader(frameHeader(1, Http2Frame.TYPE_DATA, Http2Frame.FLAG_PADDED, 1), new byte[] {0}, PING);

        var data = assertInstanceOf(Http2Frame.DataFrame.class, reader.readFrame(MAX_FRAME_SIZE));
        assertEquals(0, data.data().remaining());
        assertInstanceOf(Http2Frame.PingFrame.class, reader.readFrame(MAX_FRAME_SIZE));
    }

    @Test
    void aPadLengthOfTheWholePayloadStaysAProtocolError() {
        var reader = reader(frameHeader(2, Http2Frame.TYPE_DATA, Http2Frame.FLAG_PADDED, 1), new byte[] {2, 0}, PING);

        assertEquals(Http2ErrorCode.PROTOCOL_ERROR, errorOf(reader));
    }
}
