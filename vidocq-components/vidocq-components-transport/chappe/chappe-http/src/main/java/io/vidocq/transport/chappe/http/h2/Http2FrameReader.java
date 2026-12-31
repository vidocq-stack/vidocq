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

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;

/**
 * Reads HTTP/2 frames from a {@link ReadableByteChannel} using a shared {@link ByteBuffer}.
 *
 * <p>Frames are parsed according to RFC 9113, Section 4.1:
 * <pre>
 *   +-----------------------------------------------+
 *   |                 Length (24)                    |
 *   +---------------+---------------+---------------+
 *   |   Type (8)    |   Flags (8)   |
 *   +-+-------------+---------------+-------------------------------+
 *   |R|                 Stream Identifier (31)                      |
 *   +=+=============================================================+
 *   |                   Frame Payload (0...)                      ...
 *   +---------------------------------------------------------------+
 * </pre>
 */
public final class Http2FrameReader {

    /** Fixed size of the HTTP/2 frame header in bytes. */
    public static final int FRAME_HEADER_SIZE = 9;

    private static final Runnable NOTHING = () -> {};

    /** The length of every PRIORITY frame (RFC 9113 §6.3). */
    private static final int PRIORITY_FRAME_LENGTH = 5;

    private final ByteBuffer buffer;
    private final ReadableByteChannel channel;
    private final Runnable beforeMidFrameRead;

    /** Whether a byte of the frame being read has arrived: a read from then on waits mid-frame. */
    private boolean frameBegun;

    /** The stream error of the PRIORITY frame the last read skipped; {@code null} for any other frame. */
    private Http2ErrorCode priorityError;

    /** The stream of the PRIORITY frame the last read skipped; 0 for any other frame. */
    private int priorityStream;

    /**
     * Creates a new reader backed by the given buffer and channel.
     *
     * @param readBuffer the shared read buffer (must be in write mode initially, or empty)
     * @param channel    the channel to read from
     */
    public Http2FrameReader(ByteBuffer readBuffer, ReadableByteChannel channel) {
        this(readBuffer, channel, NOTHING);
    }

    /**
     * Creates a new reader that runs {@code beforeMidFrameRead} before each read that waits for the
     * rest of a frame already begun, never before a read at a frame boundary: the hook that bounds
     * a frame once begun (BUG-20261203-23).
     *
     * @param readBuffer         the shared read buffer (must be in write mode initially, or empty)
     * @param channel            the channel to read from
     * @param beforeMidFrameRead run on the reading thread before such a read
     */
    public Http2FrameReader(ByteBuffer readBuffer, ReadableByteChannel channel, Runnable beforeMidFrameRead) {
        this.buffer = readBuffer;
        this.channel = channel;
        this.beforeMidFrameRead = beforeMidFrameRead;
    }

    /**
     * Reads the next HTTP/2 frame from the channel.
     *
     * @param maxFrameSize the largest frame payload accepted: the SETTINGS_MAX_FRAME_SIZE this
     *     endpoint advertised, never the peer's (RFC 9113 §4.2). It must fit the read buffer.
     * @return the parsed frame, or {@code null} for PRIORITY frames (deprecated, RFC 9113 §5.3.2)
     * @throws Http2ConnectionException if a frame size or protocol error is detected
     * @throws EOFException             if the channel is closed before a full frame is read
     * @throws IOException              on I/O error
     */
    public Http2Frame readFrame(int maxFrameSize) throws IOException {
        priorityError = null;
        priorityStream = 0;
        frameBegun = buffer.hasRemaining();
        ensureReadable(FRAME_HEADER_SIZE);
        frameBegun = true;

        // Length: 24-bit big-endian unsigned integer
        int length = ((buffer.get() & 0xFF) << 16) | ((buffer.get() & 0xFF) << 8) | (buffer.get() & 0xFF);

        int type = buffer.get() & 0xFF;
        int flags = buffer.get() & 0xFF;
        int streamId = buffer.getInt() & 0x7FFFFFFF;

        if (length > maxFrameSize) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FRAME_SIZE_ERROR,
                    "Frame length " + length + " exceeds max frame size " + maxFrameSize);
        }

        ensureReadable(length);

        return switch (type) {
            case Http2Frame.TYPE_DATA -> readDataFrame(streamId, flags, length);
            case Http2Frame.TYPE_HEADERS -> readHeadersFrame(streamId, flags, length);
            case Http2Frame.TYPE_PRIORITY -> skipPriorityFrame(streamId, length);
            case Http2Frame.TYPE_RST_STREAM -> readRstStreamFrame(streamId, flags, length);
            case Http2Frame.TYPE_SETTINGS -> readSettingsFrame(streamId, flags, length);
            case Http2Frame.TYPE_PING -> readPingFrame(streamId, flags, length);
            case Http2Frame.TYPE_GOAWAY -> readGoawayFrame(streamId, flags, length);
            case Http2Frame.TYPE_WINDOW_UPDATE -> readWindowUpdateFrame(streamId, flags, length);
            case Http2Frame.TYPE_CONTINUATION -> readContinuationFrame(streamId, flags, length);
            default -> readUnknownFrame(type, streamId, flags, length);
        };
    }

    // -------------------------------------------------------------------------
    // Frame-specific readers
    // -------------------------------------------------------------------------

    /**
     * Refuses a DATA or HEADERS frame shorter than the fields its flags announce: the pad length (1 byte when
     * PADDED) and, for HEADERS, the stream dependency and weight (5 bytes when PRIORITY). Read anyway, they came
     * from the frame that follows, or past the bytes received (BUG-20261210-31). A frame too small to contain
     * mandatory frame data is a connection error FRAME_SIZE_ERROR (RFC 9113 §4.2).
     */
    private static void requireFields(String frameType, int length, int fieldsLength) throws Http2ConnectionException {
        if (length < fieldsLength) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FRAME_SIZE_ERROR,
                    frameType + " frame of " + length + " bytes is shorter than its " + fieldsLength
                            + " bytes of pad length and priority fields");
        }
    }

    private static int padLengthFieldSize(int flags) {
        return (flags & Http2Frame.FLAG_PADDED) == 0 ? 0 : 1;
    }

    private Http2Frame.DataFrame readDataFrame(int streamId, int flags, int length) throws IOException {
        requireFields("DATA", length, padLengthFieldSize(flags));
        int consumed = 0;
        int padding = 0;

        if ((flags & Http2Frame.FLAG_PADDED) != 0) {
            padding = buffer.get() & 0xFF;
            consumed += 1;
        }

        int dataLength = length - consumed - padding;
        if (dataLength < 0) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "DATA frame: pad length exceeds payload length");
        }

        byte[] dataBytes = new byte[dataLength];
        buffer.get(dataBytes);

        skipBytes(padding);

        return new Http2Frame.DataFrame(streamId, flags, ByteBuffer.wrap(dataBytes), padding);
    }

    private Http2Frame.HeadersFrame readHeadersFrame(int streamId, int flags, int length) throws IOException {
        int priorityFieldsSize = (flags & Http2Frame.FLAG_PRIORITY) == 0 ? 0 : 5;
        requireFields("HEADERS", length, padLengthFieldSize(flags) + priorityFieldsSize);
        int consumed = 0;
        int padding = 0;

        if ((flags & Http2Frame.FLAG_PADDED) != 0) {
            padding = buffer.get() & 0xFF;
            consumed += 1;
        }

        boolean hasPriority = (flags & Http2Frame.FLAG_PRIORITY) != 0;
        int streamDependency = 0;
        int weight = 0;

        if (hasPriority) {
            streamDependency = buffer.getInt() & 0x7FFFFFFF;
            weight = (buffer.get() & 0xFF) + 1; // weight stored as value-1 (RFC 9113 §6.2)
            consumed += 5;
        }

        int headerBlockLength = length - consumed - padding;
        if (headerBlockLength < 0) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.PROTOCOL_ERROR, "HEADERS frame: pad length exceeds payload length");
        }

        byte[] headerBytes = new byte[headerBlockLength];
        buffer.get(headerBytes);

        skipBytes(padding);

        return new Http2Frame.HeadersFrame(
                streamId, flags, ByteBuffer.wrap(headerBytes), hasPriority, streamDependency, weight);
    }

    /**
     * Skips a PRIORITY frame, whose signal is deprecated (RFC 9113 §5.3.2), once its frame rules are checked (§6.3):
     * on stream 0 it is a connection error PROTOCOL_ERROR (BUG-20261210-41). Of a length other than 5 it is a stream
     * error FRAME_SIZE_ERROR (BUG-20261210-42); one that makes its stream depend on itself is a stream error
     * PROTOCOL_ERROR (§5.3.1, BUG-20261211-02). Only the connection can answer a stream error: its code is kept for
     * {@link #priorityError()}.
     *
     * @return {@code null}, as for every PRIORITY frame
     */
    private Http2Frame skipPriorityFrame(int streamId, int length) throws Http2ConnectionException {
        if (streamId == 0) {
            throw new Http2ConnectionException(Http2ErrorCode.PROTOCOL_ERROR, "PRIORITY frame on stream 0");
        }
        priorityStream = streamId;
        if (length != PRIORITY_FRAME_LENGTH) {
            priorityError = Http2ErrorCode.FRAME_SIZE_ERROR;
        } else if ((buffer.getInt(buffer.position()) & 0x7FFFFFFF) == streamId) {
            priorityError = Http2ErrorCode.PROTOCOL_ERROR;
        }
        skipBytes(length);
        return null;
    }

    /**
     * The stream error of the PRIORITY frame the last {@link #readFrame} skipped, on the stream that frame names:
     * FRAME_SIZE_ERROR for a length other than 5 (RFC 9113 §6.3), PROTOCOL_ERROR for a stream that depends on itself
     * (§5.3.1); {@code null} when that frame was another one, or a valid PRIORITY frame.
     */
    Http2ErrorCode priorityError() {
        return priorityError;
    }

    /** The stream the PRIORITY frame the last {@link #readFrame} skipped names; 0 when that frame was another one. */
    int priorityStream() {
        return priorityStream;
    }

    private Http2Frame.RstStreamFrame readRstStreamFrame(int streamId, int flags, int length) throws IOException {
        if (length != 4) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FRAME_SIZE_ERROR, "RST_STREAM frame length must be 4, got " + length);
        }
        int errorCode = buffer.getInt();
        return new Http2Frame.RstStreamFrame(streamId, flags, errorCode);
    }

    private Http2Frame.SettingsFrame readSettingsFrame(int streamId, int flags, int length) throws IOException {
        boolean ack = (flags & Http2Frame.FLAG_ACK) != 0;
        if (!ack && (length % 6 != 0)) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FRAME_SIZE_ERROR,
                    "SETTINGS frame payload length must be a multiple of 6, got " + length);
        }
        if (ack && length != 0) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FRAME_SIZE_ERROR, "SETTINGS ACK frame must have empty payload, got " + length);
        }

        byte[] payload = new byte[length];
        buffer.get(payload);
        return new Http2Frame.SettingsFrame(streamId, flags, ByteBuffer.wrap(payload));
    }

    private Http2Frame.PingFrame readPingFrame(int streamId, int flags, int length) throws IOException {
        if (length != 8) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FRAME_SIZE_ERROR, "PING frame length must be 8, got " + length);
        }
        long opaqueData = buffer.getLong();
        return new Http2Frame.PingFrame(streamId, flags, opaqueData);
    }

    private Http2Frame.GoawayFrame readGoawayFrame(int streamId, int flags, int length) throws IOException {
        if (length < 8) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FRAME_SIZE_ERROR, "GOAWAY frame length must be at least 8, got " + length);
        }
        int lastStreamId = buffer.getInt() & 0x7FFFFFFF;
        int errorCode = buffer.getInt();

        int debugLength = length - 8;
        byte[] debugBytes = new byte[debugLength];
        if (debugLength > 0) {
            buffer.get(debugBytes);
        }

        return new Http2Frame.GoawayFrame(streamId, flags, lastStreamId, errorCode, ByteBuffer.wrap(debugBytes));
    }

    private Http2Frame.WindowUpdateFrame readWindowUpdateFrame(int streamId, int flags, int length) throws IOException {
        if (length != 4) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FRAME_SIZE_ERROR, "WINDOW_UPDATE frame length must be 4, got " + length);
        }
        int increment = buffer.getInt() & 0x7FFFFFFF;
        return new Http2Frame.WindowUpdateFrame(streamId, flags, increment);
    }

    private Http2Frame.ContinuationFrame readContinuationFrame(int streamId, int flags, int length) {
        byte[] headerBytes = new byte[length];
        buffer.get(headerBytes);
        return new Http2Frame.ContinuationFrame(streamId, flags, ByteBuffer.wrap(headerBytes));
    }

    private Http2Frame.UnknownFrame readUnknownFrame(int type, int streamId, int flags, int length) {
        byte[] payload = new byte[length];
        buffer.get(payload);
        return new Http2Frame.UnknownFrame(type, streamId, flags, ByteBuffer.wrap(payload));
    }

    // -------------------------------------------------------------------------
    // Buffer management
    // -------------------------------------------------------------------------

    /**
     * Ensures at least {@code needed} bytes are available in {@link #buffer}.
     *
     * <p>Compacts the buffer, reads from the channel, and flips back to read mode
     * until enough data is present.
     *
     * @param needed number of bytes required
     * @throws EOFException if the channel signals end-of-stream before data is available
     * @throws IOException  on I/O error
     */
    private void ensureReadable(int needed) throws IOException {
        // A frame the buffer cannot hold would leave no room to read into, and a read into a full
        // buffer returns 0 at once: the loop would spin forever (BUG-20261203-15). The caller's
        // maxFrameSize must fit the buffer; this is the last line of defence when it does not.
        if (needed > buffer.capacity()) {
            throw new Http2ConnectionException(
                    Http2ErrorCode.FRAME_SIZE_ERROR,
                    "Frame of " + needed + " bytes exceeds the read buffer of " + buffer.capacity());
        }
        while (buffer.remaining() < needed) {
            if (frameBegun) beforeMidFrameRead.run();
            buffer.compact();
            int read;
            try {
                read = channel.read(buffer);
            } finally {
                buffer.flip(); // a failed read leaves the buffer in read mode (CHAPPE-013)
            }
            if (read == -1) {
                throw new EOFException("Channel closed while waiting for " + needed + " bytes");
            }
            if (read == 0) {
                // The buffer had room: a blocking channel either reads a byte or ends. One that
                // returns nothing would make this loop spin instead of wait.
                throw new IOException("Channel read no byte while waiting for " + needed + " bytes");
            }
            frameBegun = true;
        }
    }

    /** Advances the buffer position by {@code n} bytes without reading them. */
    private void skipBytes(int n) {
        if (n > 0) {
            buffer.position(buffer.position() + n);
        }
    }
}
