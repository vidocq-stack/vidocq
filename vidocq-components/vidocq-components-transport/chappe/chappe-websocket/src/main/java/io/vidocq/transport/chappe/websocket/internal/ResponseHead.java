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
import java.nio.charset.StandardCharsets;

import io.vidocq.transport.chappe.api.Headers;
import io.vidocq.transport.chappe.api.internal.HeaderFields;

/**
 * The head of a server's answer to the opening handshake: its status and its headers (RFC 9112 §4, §5).
 * <p>
 * The server may be hostile: the head is bounded, only its exact syntax is read, and a refusal never quotes what the
 * server sent. The bytes after the head stay in the buffer: the first frames may come with it.
 */
record ResponseHead(int status, Headers headers) {

    /** The longest head read, its last empty line included. */
    static final int MAX_BYTES = 16 * 1024;

    private static final String MALFORMED = "The server's answer is not an HTTP/1.1 response";

    /** {@code HTTP/1.x SP nnn}. */
    private static final int STATUS_END = 12;

    /** A buffer in read mode, empty, which {@link #read} and then the frames of the connection go through. */
    static ByteBuffer newBuffer() {
        return ByteBuffer.allocate(MAX_BYTES).flip();
    }

    /**
     * Reads a head from {@code channel} through {@code buffer}, a {@linkplain #newBuffer() new one}, and leaves in it,
     * in read mode, the bytes that follow.
     *
     * @throws EOFException if the server closes the connection before the end of the head
     * @throws IOException if the head is malformed, or longer than {@value #MAX_BYTES} bytes
     */
    static ResponseHead read(ByteBuffer buffer, ReadableByteChannel channel) throws IOException {
        int length = -1;
        int scanned = 0;
        while (length < 0) {
            length = headLength(buffer, scanned);
            if (length < 0) {
                scanned = Math.max(0, buffer.limit() - 3);
                fill(buffer, channel);
            }
        }
        // The head's own bytes, without the empty line that ends it; one char per byte, as HTTP writes them.
        var head = new byte[length - 2];
        buffer.get(head).position(length);
        return parse(new String(head, StandardCharsets.ISO_8859_1));
    }

    /** The length of the head, its empty line included, {@code -1} while its end has not arrived. */
    private static int headLength(ByteBuffer buffer, int from) {
        for (int i = from; i <= buffer.limit() - 4; i++) {
            if (buffer.get(i) == '\r'
                    && buffer.get(i + 1) == '\n'
                    && buffer.get(i + 2) == '\r'
                    && buffer.get(i + 3) == '\n') {
                return i + 4;
            }
        }
        return -1;
    }

    private static void fill(ByteBuffer buffer, ReadableByteChannel channel) throws IOException {
        if (buffer.limit() == buffer.capacity()) {
            throw new IOException("The head of the server's answer is longer than " + MAX_BYTES + " bytes");
        }
        int end = buffer.limit();
        buffer.limit(buffer.capacity()).position(end);
        int read;
        try {
            read = channel.read(buffer);
        } finally {
            buffer.flip();
        }
        if (read < 0) throw new EOFException("The server closed the connection before the end of its answer");
    }

    /** @param head the lines of the head, each with its CRLF */
    private static ResponseHead parse(String head) throws IOException {
        int end = head.indexOf("\r\n");
        int status = status(head.substring(0, Math.max(0, end)));
        var headers = Headers.builder();
        int start = end + 2;
        while (start < head.length()) {
            end = head.indexOf("\r\n", start);
            int colon = head.indexOf(':', start);
            if (colon < 0 || colon > end) throw new IOException(MALFORMED);
            String name = head.substring(start, colon);
            String value = head.substring(colon + 1, end).strip();
            // A line that continues the one before it (obs-fold), or a line break of its own, is not a valid field.
            if (!HeaderFields.isValid(name, value)) throw new IOException(MALFORMED);
            headers.add(name, value);
            start = end + 2;
        }
        return new ResponseHead(status, headers.build());
    }

    /** The status of a line {@code HTTP/1.x nnn}, with or without a reason after it. */
    private static int status(String line) throws IOException {
        boolean valid = line.length() >= STATUS_END
                && line.startsWith("HTTP/1.")
                && isDigit(line.charAt(7))
                && line.charAt(8) == ' '
                && line.charAt(9) >= '1'
                && isDigit(line.charAt(9))
                && isDigit(line.charAt(10))
                && isDigit(line.charAt(11))
                && (line.length() == STATUS_END || line.charAt(STATUS_END) == ' ')
                && HeaderFields.isFieldValue(line);
        if (!valid) throw new IOException(MALFORMED);
        return Integer.parseInt(line, 9, STATUS_END, 10);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }
}
