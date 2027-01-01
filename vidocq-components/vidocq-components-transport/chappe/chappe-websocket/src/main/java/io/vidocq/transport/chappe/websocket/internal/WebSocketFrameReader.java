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

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.util.Arrays;
import java.util.function.LongSupplier;

import io.vidocq.transport.chappe.websocket.CloseCodes;

/**
 * Reads incoming WebSocket frames — RFC 6455 §5.2.
 * <p>
 * The server requires all client frames to be masked, and a client that no server frame is (§5.1):
 * a frame that breaks the rule causes a {@link WebSocketProtocolException} with
 * {@link CloseCodes#PROTOCOL_ERROR}.
 * <p>
 * The source buffer ({@code src}) is in read mode (after {@code flip()}) and is
 * consumed progressively. When it is empty, data is read from the channel.
 * <p>
 * The payload is held as its bytes arrive, never ahead of them: a header alone, whatever length it
 * declares, costs at most {@link #FIRST_CHUNK} bytes, and the array grows as the payload comes in
 * (BUG-20261203-20).
 */
public final class WebSocketFrameReader {

    /** What a payload's array starts with when its bytes are not all in {@code src} yet: one read buffer. */
    static final int FIRST_CHUNK = 16 * 1024;

    /** The longest array the JVM allocates: no payload is accepted past it, whatever the limit. */
    static final int MAX_PAYLOAD = Integer.MAX_VALUE - 8;

    private final long maxPayloadSize;
    private final WebSocketRole role;

    /**
     * A reader of the server's side.
     *
     * @param maxPayloadSize the longest payload accepted; above {@link #MAX_PAYLOAD}, that bound applies
     */
    public WebSocketFrameReader(long maxPayloadSize) {
        this(maxPayloadSize, WebSocketRole.SERVER);
    }

    /** @param role the side that reads: it decides whether the peer's frames must be masked, or must not */
    WebSocketFrameReader(long maxPayloadSize, WebSocketRole role) {
        this.maxPayloadSize = Math.min(maxPayloadSize, MAX_PAYLOAD);
        this.role = role;
    }

    /**
     * Reads a complete frame from {@code src}, filling via {@code channel} if necessary.
     *
     * @throws WebSocketProtocolException RFC violation (missing mask, non-zero RSV, payload too long, invalid opcode)
     * @throws EOFException               connection closed by the peer without a prior Close frame
     */
    public WebSocketFrame readFrame(ByteBuffer src, ReadableByteChannel channel) throws IOException {
        return readFrame(src, new FrameChannels(channel, channel), new MessageBudget(maxPayloadSize, 0), role);
    }

    /**
     * Reads a complete frame, its first byte from {@code channels.idle()}, the rest from {@code
     * channels.inFrame()}, and refuses from its header a data frame that would take its message past {@code
     * budget}. {@code role} is the side that reads.
     *
     * @throws WebSocketProtocolException RFC violation, or a message too big ({@link CloseCodes#MESSAGE_TOO_BIG})
     * @throws EOFException               connection closed by the peer without a prior Close frame
     */
    static WebSocketFrame readFrame(ByteBuffer src, FrameChannels channels, MessageBudget budget, WebSocketRole role)
            throws IOException {
        ensure(src, channels.idle(), 1);
        ensure(src, channels.inFrame(), 2);
        int b0 = src.get() & 0xFF;
        int b1 = src.get() & 0xFF;

        boolean fin = (b0 & 0x80) != 0;
        int rsv = b0 & 0x70;
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        int len7 = b1 & 0x7F;

        checkHeader(fin, rsv, opcode, masked, role, len7);
        long payloadLen = readPayloadLength(len7, src, channels.inFrame());
        budget.check(opcode, payloadLen);
        ReadableByteChannel payloadChannel = (opcode & 0x8) == 0 ? channels.dataPayload() : channels.inFrame();

        if (!masked) {
            byte[] payload = readPayload(src, payloadChannel, (int) payloadLen);
            return new WebSocketFrame(fin, opcode, ByteBuffer.wrap(payload));
        }
        ensure(src, channels.inFrame(), 4);
        var mask = new byte[4];
        src.get(mask);

        byte[] payload = readPayload(src, payloadChannel, (int) payloadLen);
        for (int i = 0; i < payload.length; i++) {
            payload[i] ^= mask[i & 3];
        }
        return new WebSocketFrame(fin, opcode, ByteBuffer.wrap(payload));
    }

    /**
     * The {@code length} bytes of a payload, in an array that grows as they arrive: it starts with what
     * {@code src} holds, or {@link #FIRST_CHUNK}, and doubles, up to {@code length}, each time it is full.
     */
    private static byte[] readPayload(ByteBuffer src, ReadableByteChannel channel, int length) throws IOException {
        int atHand = Math.max(src.remaining(), FIRST_CHUNK);
        var payload = new byte[Math.min(length, atHand)];
        int read = 0;
        while (read < length) {
            if (!src.hasRemaining()) {
                fill(src, channel);
            }
            if (read == payload.length) {
                payload = Arrays.copyOf(payload, (int) Math.min(length, 2L * payload.length));
            }
            int take = Math.min(src.remaining(), payload.length - read);
            src.get(payload, read, take);
            read += take;
        }
        return payload;
    }

    /**
     * Where a frame is read from: its first byte from {@code idle}, a wait between two frames that nothing
     * bounds, the rest from {@code inFrame}, which the server bounds by {@code readTimeout}, but for the payload of a
     * data frame, read from {@code dataPayload}: {@code inFrame} too, unless the reader bounds that payload as a whole
     * (the message deadline {@link MessageBudget#onDataFrame} arms), where a bound on each read of it would end the
     * session at the same time, without the Close frame the deadline sends.
     */
    record FrameChannels(ReadableByteChannel idle, ReadableByteChannel inFrame, ReadableByteChannel dataPayload) {

        FrameChannels(ReadableByteChannel idle, ReadableByteChannel inFrame) {
            this(idle, inFrame, inFrame);
        }
    }

    /**
     * What a data frame may carry: up to the limit for the first frame of a message, what is left of it after
     * the {@code assembled} bytes of the message for a continuation. Control frames are bounded by RFC 6455
     * §5.5 alone. The limit is read once the frame's header arrived, not before the wait for it: a limit
     * another thread changed meanwhile applies to that frame. {@code onDataFrame} runs once a data frame's header
     * passed that check, before its payload is read: the reader of a session starts the deadline of its message there,
     * so that a payload that comes slowly is bounded as a whole.
     */
    record MessageBudget(LongSupplier maxMessageSize, long assembled, Runnable onDataFrame) {

        MessageBudget(long maxMessageSize, long assembled) {
            this(() -> maxMessageSize, assembled, () -> {});
        }

        void check(int opcode, long payloadLength) throws WebSocketProtocolException {
            if ((opcode & 0x8) != 0) return;
            long max = maxMessageSize.getAsLong();
            long already = opcode == WebSocketFrame.OP_CONTINUATION ? assembled : 0;
            if (payloadLength > max - already) {
                throw new WebSocketProtocolException(
                        CloseCodes.MESSAGE_TOO_BIG,
                        "Message of at least " + (already + payloadLength) + " bytes > max " + max);
            }
            onDataFrame.run();
        }
    }

    /** A client masks every frame, a server none (RFC 6455 §5.1). */
    private static void checkMasked(boolean masked, WebSocketRole role) throws WebSocketProtocolException {
        if (role == WebSocketRole.SERVER && !masked) {
            throw new WebSocketProtocolException(
                    CloseCodes.PROTOCOL_ERROR, "Client frame must be masked (RFC 6455 §5.1)");
        }
        if (role == WebSocketRole.CLIENT && masked) {
            throw new WebSocketProtocolException(
                    CloseCodes.PROTOCOL_ERROR, "Server frame must not be masked (RFC 6455 §5.1)");
        }
    }

    /** Checks the first two bytes of a frame against RFC 6455 §5.2 and §5.5. */
    private static void checkHeader(boolean fin, int rsv, int opcode, boolean masked, WebSocketRole role, int len7)
            throws WebSocketProtocolException {
        if (rsv != 0) {
            throw new WebSocketProtocolException(
                    CloseCodes.PROTOCOL_ERROR, "RSV bits set without negotiated extension");
        }
        checkMasked(masked, role);
        if (!isKnownOpcode(opcode)) {
            throw new WebSocketProtocolException(
                    CloseCodes.PROTOCOL_ERROR, "Unknown opcode: 0x" + Integer.toHexString(opcode));
        }
        boolean isControl = (opcode & 0x8) != 0;
        if (isControl && !fin) {
            throw new WebSocketProtocolException(CloseCodes.PROTOCOL_ERROR, "Control frame must not be fragmented");
        }
        if (isControl && len7 > 125) {
            throw new WebSocketProtocolException(CloseCodes.PROTOCOL_ERROR, "Control frame payload > 125");
        }
    }

    /** The payload length: {@code len7} itself, or the 16-bit or 64-bit extended length that follows it. */
    private static long readPayloadLength(int len7, ByteBuffer src, ReadableByteChannel channel) throws IOException {
        long payloadLen;
        if (len7 < 126) {
            payloadLen = len7;
        } else if (len7 == 126) {
            ensure(src, channel, 2);
            payloadLen = ((src.get() & 0xFFL) << 8) | (src.get() & 0xFFL);
        } else {
            ensure(src, channel, 8);
            payloadLen = src.getLong();
            if (payloadLen < 0) {
                throw new WebSocketProtocolException(CloseCodes.PROTOCOL_ERROR, "Negative 64-bit payload length");
            }
        }
        return payloadLen;
    }

    private static boolean isKnownOpcode(int opcode) {
        return switch (opcode) {
            case WebSocketFrame.OP_CONTINUATION,
                    WebSocketFrame.OP_TEXT,
                    WebSocketFrame.OP_BINARY,
                    WebSocketFrame.OP_CLOSE,
                    WebSocketFrame.OP_PING,
                    WebSocketFrame.OP_PONG -> true;
            default -> false;
        };
    }

    /** Ensures that at least {@code n} bytes are available in {@code src}, reading from the channel if needed. */
    private static void ensure(ByteBuffer src, ReadableByteChannel channel, int n) throws IOException {
        while (src.remaining() < n) {
            fill(src, channel);
        }
    }

    private static void fill(ByteBuffer src, ReadableByteChannel channel) throws IOException {
        // Compact remaining bytes at buffer start, then read.
        src.compact();
        int n;
        try {
            n = channel.read(src);
        } finally {
            src.flip(); // a failed read leaves the buffer in read mode (CHAPPE-013)
        }
        if (n < 0) {
            throw new EOFException("Connection closed mid-frame");
        }
    }
}
