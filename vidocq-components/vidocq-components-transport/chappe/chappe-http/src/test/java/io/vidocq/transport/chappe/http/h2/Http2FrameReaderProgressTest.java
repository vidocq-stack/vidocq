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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.time.Duration;

import org.junit.jupiter.api.Test;

/**
 * The frame reader never loops without progress (BUG-20261203-15): a frame its buffer cannot hold,
 * or a channel that hands no byte into a buffer with room, ends the read with an error instead of
 * spinning on the connection's thread.
 */
class Http2FrameReaderProgressTest {

    /** A frame header announcing {@code length} bytes of an extension type on stream 0. */
    private static byte[] frameHeader(int length) {
        return new byte[] {(byte) (length >>> 16), (byte) (length >>> 8), (byte) length, (byte) 0xFA, 0, 0, 0, 0, 0};
    }

    /** A channel that serves {@code bytes}, then endless zeros: a peer that keeps sending. */
    private static ReadableByteChannel endless(byte[] bytes) {
        return new ReadableByteChannel() {
            private int served;

            @Override
            public int read(ByteBuffer dst) {
                int n = 0;
                while (dst.hasRemaining()) {
                    dst.put(served < bytes.length ? bytes[served] : 0);
                    served++;
                    n++;
                }
                return n;
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
                // Nothing to release: the channel serves bytes from memory.
            }
        };
    }

    @Test
    void aFrameLargerThanTheBufferIsAFrameSizeErrorNotASpin() {
        var buffer = ByteBuffer.allocate(1_024).flip();
        var reader = new Http2FrameReader(buffer, endless(frameHeader(2_000)));

        var error = assertTimeoutPreemptively(
                Duration.ofSeconds(5),
                () -> assertThrows(Http2ConnectionException.class, () -> reader.readFrame(1 << 20)));
        assertEquals(Http2ErrorCode.FRAME_SIZE_ERROR, error.errorCode());
    }

    @Test
    void aChannelThatReadsNothingIntoRoomEndsTheRead() {
        var buffer = ByteBuffer.allocate(1_024).flip();
        ReadableByteChannel stalled = new ReadableByteChannel() {
            @Override
            public int read(ByteBuffer dst) {
                return 0;
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
                // Nothing to release: the channel holds no resource.
            }
        };
        var reader = new Http2FrameReader(buffer, stalled);

        assertTimeoutPreemptively(
                Duration.ofSeconds(5), () -> assertThrows(IOException.class, () -> reader.readFrame(16_384)));
    }
}
