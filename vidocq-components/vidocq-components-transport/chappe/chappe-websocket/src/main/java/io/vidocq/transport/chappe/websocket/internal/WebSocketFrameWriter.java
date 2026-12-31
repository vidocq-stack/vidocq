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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.security.SecureRandom;

/**
 * Writes outgoing WebSocket frames — RFC 6455 §5.2.
 * <p>
 * Server frames are never masked, client frames always are (§5.1): {@link #writeFrame} is the server's,
 * {@link #writeMaskedFrame} the client's. The methods are
 * <em>not thread-safe</em>: serialization is ensured by {@code WebSocketConnection}
 * via a {@code ReentrantLock} to avoid frame interleaving (§5.4).
 */
public final class WebSocketFrameWriter {

    /** The most a masked frame holds of its payload at once: what the transport writes in one slice. */
    private static final int SLICE = 16 * 1024;

    /** The longest header of a masked frame: 2 bytes, 8 of extended length, 4 of masking key. */
    private static final int MASKED_HEADER_MAX = 14;

    /** Where the masking keys come from: one a peer, or a script it runs, cannot predict (RFC 6455 §5.3, §10.3). */
    private static final SecureRandom MASKS = new SecureRandom();

    /** Complete frame: FIN=1, given opcode, unmasked payload. */
    public static void writeFrame(WritableByteChannel channel, int opcode, ByteBuffer payload) throws IOException {
        writeHeader(channel, true, opcode, payload.remaining());
        flush(channel, payload);
    }

    /** Complete frame with explicit FIN (for fragmentation). */
    public static void writeFrame(WritableByteChannel channel, boolean fin, int opcode, ByteBuffer payload)
            throws IOException {
        writeHeader(channel, fin, opcode, payload.remaining());
        flush(channel, payload);
    }

    /**
     * A frame of a client: masked with a fresh key. The payload is masked in a buffer of this method's own, slice by
     * slice: the caller's bytes are left as they were, and a long message is not held twice.
     */
    static void writeMaskedFrame(WritableByteChannel channel, boolean fin, int opcode, ByteBuffer payload)
            throws IOException {
        int key = MASKS.nextInt();
        var out = ByteBuffer.allocate(Math.min(MASKED_HEADER_MAX + payload.remaining(), SLICE));
        putHeader(out, fin, opcode, payload.remaining(), 0x80);
        out.putInt(key);
        do {
            putMasked(out, payload, key);
            flush(channel, out.flip());
            out.clear();
        } while (payload.hasRemaining());
    }

    /**
     * Moves to {@code out} what it can take of {@code payload}, masked with {@code key}. All of what is left, or a
     * multiple of 8 bytes, so that the key is always applied from its first byte.
     */
    private static void putMasked(ByteBuffer out, ByteBuffer payload, int key) {
        int length = payload.remaining() <= out.remaining() ? payload.remaining() : out.remaining() & ~7;
        int start = out.position();
        out.put(start, payload, payload.position(), length);
        payload.position(payload.position() + length);
        out.position(start + length);

        long wide = ((long) key << 32) | (key & 0xFFFF_FFFFL);
        int i = 0;
        for (; i <= length - 8; i += 8) {
            out.putLong(start + i, out.getLong(start + i) ^ wide);
        }
        for (; i < length; i++) {
            out.put(start + i, (byte) ((out.get(start + i) & 0xFF) ^ (key >>> (24 - 8 * (i & 3)))));
        }
    }

    private static void writeHeader(WritableByteChannel channel, boolean fin, int opcode, long payloadLen)
            throws IOException {
        // Max header = 2 (base) + 8 (extended payload) = 10 bytes, no masking on server side.
        var hdr = ByteBuffer.allocate(10);
        putHeader(hdr, fin, opcode, payloadLen, 0);
        hdr.flip();
        flush(channel, hdr);
    }

    /** The header up to the payload's length; {@code maskBit} is {@code 0x80} for a masked frame, else {@code 0}. */
    private static void putHeader(ByteBuffer hdr, boolean fin, int opcode, long payloadLen, int maskBit) {
        int b0 = (fin ? 0x80 : 0) | (opcode & 0x0F);
        hdr.put((byte) b0);

        if (payloadLen < 126) {
            hdr.put((byte) (maskBit | (payloadLen & 0x7F)));
        } else if (payloadLen <= 0xFFFF) {
            hdr.put((byte) (maskBit | 126));
            hdr.putShort((short) payloadLen);
        } else {
            hdr.put((byte) (maskBit | 127));
            hdr.putLong(payloadLen);
        }
    }

    private static void flush(WritableByteChannel channel, ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }

    private WebSocketFrameWriter() {}
}
