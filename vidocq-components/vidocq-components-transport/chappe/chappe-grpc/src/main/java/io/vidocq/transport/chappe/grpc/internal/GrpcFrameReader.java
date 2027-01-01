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
package io.vidocq.transport.chappe.grpc.internal;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads a gRPC message (5-byte prefix + payload) from an InputStream.
 * <p>
 * Format (gRPC Core protocol):
 * <pre>
 * +--------+----------------+------------------------+
 * | 1 byte | 4 bytes (BE)   | N bytes                |
 * | compr  | length         | payload                |
 * +--------+----------------+------------------------+
 * </pre>
 * <ul>
 *   <li>{@code compr}: compression flag (0 = identity, 1 = compressed with {@code grpc-encoding})</li>
 *   <li>{@code length}: payload length, big-endian, unsigned</li>
 * </ul>
 * <p>
 * A reader serves one stream: once a read failed it refuses every later one (see {@link #readMessage}), so it must
 * not be reused for another stream.
 */
public final class GrpcFrameReader {

    /** Maximum size of a received message (4 MiB by default, aligned with grpc-java). */
    public static final int DEFAULT_MAX_MESSAGE_SIZE = 4 * 1024 * 1024;

    /**
     * Decompressor for an already extracted payload. Receives the compressed bytes,
     * must return the decompressed bytes. Throws {@link IOException} if the
     * format is corrupted.
     * <p>
     * The payload comes from the peer and may expand without bound: an implementation
     * must stop inflating once its output passes the reader's maximum message size. The
     * reader refuses a longer result, but only after the memory has been spent.
     */
    @FunctionalInterface
    public interface Decompressor {
        byte[] decompress(byte[] compressed) throws IOException;
    }

    /**
     * What a reader does around the read of the payload of a message whose prefix it read: the bytes it is about to
     * hold are charged to the budgets of the connection and the server, and the wait for them has a progress bound
     * (BUG-20270101-103). {@link #begin} refuses a message that does not fit with a {@link
     * GrpcMessageTooLargeException}; {@link #end} is called once the payload is read or its read failed.
     */
    interface PayloadGuard {
        void begin(long length) throws IOException;

        void end(long length);
    }

    private final int maxMessageSize;
    private final Decompressor decompressor;
    private final PayloadGuard guard;
    /**
     * The failure of an earlier read: a message refused for its size or for the inflate budget of its connection, a
     * prefix that is not one, a truncated frame, a failure of the stream. Once set, the stream cannot be read past it,
     * and every later read fails as {@link #again} says: a read past an invalid flag would take the next bytes for a
     * prefix (BUG-20261210-76). This state is why a reader serves one stream only.
     */
    private IOException failure;

    public GrpcFrameReader() {
        this(DEFAULT_MAX_MESSAGE_SIZE, null);
    }

    public GrpcFrameReader(int maxMessageSize) {
        this(maxMessageSize, null);
    }

    /**
     * @param decompressor decompressor applied to messages whose prefix has
     *                     {@code compressed=1}. If {@code null}, an incoming
     *                     compressed message causes a {@link GrpcFrameException}.
     */
    public GrpcFrameReader(int maxMessageSize, Decompressor decompressor) {
        this(maxMessageSize, decompressor, null);
    }

    /**
     * @param guard what runs around the read of each payload; {@code null} for none
     */
    GrpcFrameReader(int maxMessageSize, Decompressor decompressor, PayloadGuard guard) {
        this.maxMessageSize = maxMessageSize;
        this.decompressor = decompressor;
        this.guard = guard;
    }

    /**
     * Reads the next message.
     *
     * @return the payload bytes (decompressed if needed), or {@code null}
     *         if the InputStream is closed (clean EOF)
     * @throws IOException        if I/O fails or the format is invalid
     * @throws GrpcFrameException if the declared length or the decompressed
     *                            message exceeds {@code maxMessageSize}, or if a
     *                            compressed message arrives without a
     *                            configured decompressor. Once a read has failed, for
     *                            a message refused for its size, an invalid prefix, a
     *                            truncated frame or a failure of the stream, every
     *                            later call throws too, without reading: what is left
     *                            of the stream is not a sequence of frames
     *                            (BUG-20261210-76). A size refusal comes back as a new
     *                            {@link GrpcMessageTooLargeException} and a framing
     *                            error as a new {@link GrpcFrameException}, each with
     *                            the first message; any other failure (the
     *                            {@link EOFException} of a truncated frame, an I/O
     *                            failure of the stream) as a new {@code IOException}
     *                            whose message starts "The gRPC message stream failed
     *                            earlier: " and whose cause is the first failure. The
     *                            reader keeps that state: it serves one stream and must
     *                            not be reused for another
     */
    public byte[] readMessage(InputStream in) throws IOException {
        if (failure != null) {
            throw again(failure);
        }
        try {
            return readFrame(in);
        } catch (IOException e) {
            failure = e;
            throw e;
        }
    }

    /**
     * The exception of a read after {@code earlier}: a new exception of its kind, with its message, for a size refusal
     * or a framing error; for any other failure, a new {@code IOException} that names it and has it as its cause.
     */
    private static IOException again(IOException earlier) {
        String message = earlier.getMessage();
        return switch (earlier) {
            case GrpcMessageTooLargeException _ -> new GrpcMessageTooLargeException(message);
            case GrpcFrameException _ -> new GrpcFrameException(message);
            default -> new IOException("The gRPC message stream failed earlier: " + message, earlier);
        };
    }

    private byte[] readPayload(InputStream in, long len) throws IOException {
        if (guard == null || len == 0) return in.readNBytes((int) len);
        guard.begin(len);
        try {
            return in.readNBytes((int) len);
        } finally {
            guard.end(len);
        }
    }

    private byte[] readFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 == -1)
            return null; // NOSONAR java:S1168 - null ends the stream, as in GrpcCall#receive; an empty array is a
        // message

        int compressed = b0 & 0xFF;
        if (compressed != 0 && compressed != 1) {
            throw new GrpcFrameException("Invalid gRPC compression flag: " + compressed);
        }

        int b1 = in.read();
        int b2 = in.read();
        int b3 = in.read();
        int b4 = in.read();
        if ((b1 | b2 | b3 | b4) < 0) {
            throw new EOFException("Truncated gRPC frame header");
        }

        long len = ((long) (b1 & 0xFF) << 24) | ((b2 & 0xFF) << 16) | ((b3 & 0xFF) << 8) | (b4 & 0xFF);
        if (len > maxMessageSize) {
            throw new GrpcMessageTooLargeException(maxMessageSize);
        }

        byte[] payload = readPayload(in, len);
        if (payload.length != len) {
            throw new EOFException("Truncated gRPC payload: got " + payload.length + " / " + len);
        }

        if (compressed == 1) {
            if (decompressor == null) {
                throw new GrpcFrameException("gRPC compressed message received but no decompressor configured "
                        + "(client should send grpc-encoding header or use identity)");
            }
            byte[] message = decompressor.decompress(payload);
            if (message.length > maxMessageSize) {
                throw new GrpcMessageTooLargeException(maxMessageSize);
            }
            return message;
        }
        return payload;
    }
}
