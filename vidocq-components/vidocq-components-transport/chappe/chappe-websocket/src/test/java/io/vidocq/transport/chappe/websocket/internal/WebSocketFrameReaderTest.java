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
package io.vidocq.transport.chappe.websocket.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.util.Arrays;

import io.vidocq.transport.chappe.websocket.CloseCodes;

import org.junit.jupiter.api.Test;

/**
 * The frame reader allocates a payload as its bytes arrive, never from the length a frame header
 * declares (BUG-20261203-20): a header alone costs the server nothing, whatever length it announces.
 */
class WebSocketFrameReaderTest {

    /** The frame limit the server applied before BUG-20261203-20. */
    private static final long OLD_LIMIT = 64L * 1024 * 1024;

    private static final int MIB = 1024 * 1024;

    private static final byte[] MASK = {0x5A, (byte) 0xC3, 0x17, (byte) 0x88};

    @Test
    void aDeclaredLengthAllocatesNothingBeforeThePayloadArrives() {
        var src = buffer(header(true, WebSocketFrame.OP_BINARY, 48L * MIB));
        var reader = new WebSocketFrameReader(OLD_LIMIT);

        long before = Allocations.currentThreadBytes();
        assertThrows(EOFException.class, () -> reader.readFrame(src, new ChunkedChannel(new byte[0], 1)));
        long allocated = Allocations.currentThreadBytes() - before;

        assertTrue(allocated < MIB, "a 48 MiB header and no payload allocated " + allocated + " bytes");
    }

    @Test
    void aLargeFrameArrivingInSmallReadsIsReadWholeAndUnmasked() throws IOException {
        var payload = new byte[3 * MIB + 7];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31 + 7);
        var wire = concat(header(true, WebSocketFrame.OP_BINARY, payload.length), masked(payload));
        var src = ByteBuffer.allocate(16 * 1024).flip();

        var frame = new WebSocketFrameReader(OLD_LIMIT).readFrame(src, new ChunkedChannel(wire, 1000));

        assertEquals(WebSocketFrame.OP_BINARY, frame.opcode());
        assertTrue(frame.fin());
        assertArrayEquals(payload, bytes(frame.payload()));
    }

    @Test
    void aFrameOverTheLimitIsRefusedFromItsHeader() {
        var src = buffer(header(true, WebSocketFrame.OP_TEXT, 1001));

        var refused = assertThrows(WebSocketProtocolException.class, () -> new WebSocketFrameReader(1000)
                .readFrame(src, new ChunkedChannel(new byte[0], 1)));

        assertEquals(CloseCodes.MESSAGE_TOO_BIG, refused.closeCode());
    }

    @Test
    void aLimitPastWhatAnArrayHoldsRefusesALongerFrameInsteadOfFailing() {
        var src = buffer(header(true, WebSocketFrame.OP_BINARY, 3L * 1024 * MIB));

        var refused = assertThrows(WebSocketProtocolException.class, () -> new WebSocketFrameReader(Long.MAX_VALUE)
                .readFrame(src, new ChunkedChannel(new byte[0], 1)));

        assertEquals(CloseCodes.MESSAGE_TOO_BIG, refused.closeCode());
    }

    @Test
    void aContinuationPastWhatTheMessageHasLeftIsRefusedFromItsHeader() {
        var src = buffer(header(true, WebSocketFrame.OP_CONTINUATION, 401));
        var channels = channels(new ChunkedChannel(new byte[0], 1));

        var refused = assertThrows(
                WebSocketProtocolException.class,
                () -> WebSocketFrameReader.readFrame(
                        src, channels, new WebSocketFrameReader.MessageBudget(1000, 600), WebSocketRole.SERVER));

        assertEquals(CloseCodes.MESSAGE_TOO_BIG, refused.closeCode());
        assertTrue(refused.getMessage().contains("1001"), refused.getMessage());
    }

    @Test
    void aFrameStartingAMessageIsCountedFromZero() throws IOException {
        // A text frame while 600 bytes are assembled is the connection's protocol error, not a message too big.
        var payload = new byte[700];
        var src = buffer(concat(header(true, WebSocketFrame.OP_TEXT, payload.length), masked(payload)));

        var frame = WebSocketFrameReader.readFrame(
                src,
                channels(new ChunkedChannel(new byte[0], 1)),
                new WebSocketFrameReader.MessageBudget(1000, 600),
                WebSocketRole.SERVER);

        assertEquals(700, frame.payload().remaining());
    }

    @Test
    void controlFramesAreNotCountedAgainstTheMessage() throws IOException {
        var src = buffer(concat(header(true, WebSocketFrame.OP_PING, 10), masked(new byte[10])));

        var frame = WebSocketFrameReader.readFrame(
                src,
                channels(new ChunkedChannel(new byte[0], 1)),
                new WebSocketFrameReader.MessageBudget(0, 0),
                WebSocketRole.SERVER);

        assertEquals(WebSocketFrame.OP_PING, frame.opcode());
    }

    @Test
    void onlyTheFirstByteOfAFrameIsReadFromTheIdleChannel() throws IOException {
        var payload = new byte[40_000];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) i;
        var wire = concat(header(true, WebSocketFrame.OP_BINARY, payload.length), masked(payload));
        var idle = new ChunkedChannel(new byte[] {wire[0]}, 1);
        var inFrame = new ChunkedChannel(Arrays.copyOfRange(wire, 1, wire.length), 4096);
        var src = ByteBuffer.allocate(16 * 1024).flip();

        var frame = WebSocketFrameReader.readFrame(
                src,
                new WebSocketFrameReader.FrameChannels(idle, inFrame),
                new WebSocketFrameReader.MessageBudget(MIB, 0),
                WebSocketRole.SERVER);

        assertArrayEquals(payload, bytes(frame.payload()));
        assertEquals(1, idle.reads(), "one read waits for the frame, the rest are bounded");
    }

    private static WebSocketFrameReader.FrameChannels channels(ReadableByteChannel channel) {
        return new WebSocketFrameReader.FrameChannels(channel, channel);
    }

    // -- Wire helpers --

    /** A client frame header: FIN, opcode, the mask bit, the shortest length encoding, then {@link #MASK}. */
    static byte[] header(boolean fin, int opcode, long length) {
        var out = new ByteArrayOutputStream();
        out.write((fin ? 0x80 : 0) | opcode);
        if (length < 126) {
            out.write(0x80 | (int) length);
        } else if (length <= 0xFFFF) {
            out.write(0x80 | 126);
            out.write((int) (length >>> 8));
            out.write((int) length);
        } else {
            out.write(0x80 | 127);
            for (int shift = 56; shift >= 0; shift -= 8) out.write((int) (length >>> shift));
        }
        out.writeBytes(MASK);
        return out.toByteArray();
    }

    static byte[] masked(byte[] payload) {
        var out = new byte[payload.length];
        for (int i = 0; i < payload.length; i++) out[i] = (byte) (payload[i] ^ MASK[i & 3]);
        return out;
    }

    static byte[] concat(byte[] first, byte[] second) {
        var both = new byte[first.length + second.length];
        System.arraycopy(first, 0, both, 0, first.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    /** {@code bytes} in a buffer in read mode, with room for nothing else. */
    static ByteBuffer buffer(byte[] bytes) {
        return ByteBuffer.wrap(bytes);
    }

    static byte[] bytes(ByteBuffer buffer) {
        var out = new byte[buffer.remaining()];
        buffer.duplicate().get(out);
        return out;
    }

    /** Hands out {@code wire} at most {@code chunk} bytes per read, then reports EOF. */
    static final class ChunkedChannel implements ReadableByteChannel {

        private final byte[] wire;
        private final int chunk;
        private int position;
        private int reads;

        ChunkedChannel(byte[] wire, int chunk) {
            this.wire = wire;
            this.chunk = chunk;
        }

        @Override
        public int read(ByteBuffer dst) {
            reads++;
            if (position == wire.length) return -1;
            int n = Math.min(chunk, Math.min(dst.remaining(), wire.length - position));
            dst.put(wire, position, n);
            position += n;
            return n;
        }

        int reads() {
            return reads;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // nothing to release
        }
    }
}
