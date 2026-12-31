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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The reader runs its mid-frame hook before each read that waits for the rest of a frame it has
 * begun, and never before a read at a frame boundary: the hook arms the bound of a frame once begun,
 * which must not bound the wait for a next frame (BUG-20261203-23).
 */
class Http2FrameReaderMidFrameTest {

    /** A PING frame: a 9-byte header and 8 bytes of payload, 17 bytes in all. */
    private static final byte[] PING = {0, 0, 8, 0x6, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8};

    /** A channel handing one chunk per read, then EOF; it records the hook calls seen before each read. */
    private static final class ChunkedChannel implements ReadableByteChannel {
        private final ArrayDeque<byte[]> chunks;
        final List<Integer> hooksBeforeRead = new ArrayList<>();
        int hooks;

        ChunkedChannel(byte[]... chunks) {
            this.chunks = new ArrayDeque<>(Arrays.asList(chunks));
        }

        @Override
        public int read(ByteBuffer dst) {
            hooksBeforeRead.add(hooks);
            byte[] chunk = chunks.poll();
            if (chunk == null) return -1;
            dst.put(chunk);
            return chunk.length;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // Nothing to release: the chunks are in memory.
        }
    }

    private static byte[] slice(byte[] bytes, int from, int to) {
        return Arrays.copyOfRange(bytes, from, to);
    }

    private static List<Integer> readPings(ChunkedChannel channel, int frames) throws IOException {
        var reader = new Http2FrameReader(ByteBuffer.allocate(1_024).flip(), channel, () -> channel.hooks++);
        for (int i = 0; i < frames; i++) {
            assertInstanceOf(Http2Frame.PingFrame.class, reader.readFrame(16_384));
        }
        return channel.hooksBeforeRead;
    }

    @Test
    void wholeFramesNeverRunTheHook() throws IOException {
        var channel = new ChunkedChannel(PING, PING);

        assertEquals(List.of(0, 0), readPings(channel, 2));
    }

    @Test
    void aFrameInSlicesRunsTheHookBeforeEachReadAfterItsFirstBytes() throws IOException {
        var channel = new ChunkedChannel(slice(PING, 0, 4), slice(PING, 4, 9), slice(PING, 9, 17));

        assertEquals(List.of(0, 1, 2), readPings(channel, 1));
    }

    @Test
    void aPayloadAfterAWholeHeaderIsAMidFrameRead() throws IOException {
        var channel = new ChunkedChannel(slice(PING, 0, 9), slice(PING, 9, 17));

        assertEquals(List.of(0, 1), readPings(channel, 1));
    }

    @Test
    void theNextFrameStartsWithoutTheHookOnceTheBufferIsEmpty() throws IOException {
        var channel = new ChunkedChannel(slice(PING, 0, 9), slice(PING, 9, 17), PING);

        assertEquals(List.of(0, 1, 1), readPings(channel, 2));
    }
}
