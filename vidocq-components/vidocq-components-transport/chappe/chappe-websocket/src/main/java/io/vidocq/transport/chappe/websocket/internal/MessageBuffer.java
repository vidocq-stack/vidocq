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

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * The bytes of a fragmented message, as its fragments arrive. Read and written by the reading thread only.
 * <p>
 * The array doubles as it fills, but never past the limit of the message: a {@code ByteArrayOutputStream} doubles
 * without a bound, and holds up to twice the limit for a message that is only past half of it. A message cannot
 * need more than the limit, which the frame reader enforces from each frame's header, so the room held never does
 * either.
 */
final class MessageBuffer {

    private byte[] data;
    private int size;

    /** @param initialCapacity the room to start with: the size of the message's first fragment */
    MessageBuffer(int initialCapacity) {
        this.data = new byte[initialCapacity];
    }

    /**
     * Appends {@code length} bytes of {@code source} from {@code offset}.
     *
     * @param limit the largest message accepted: the array grows up to it, and past it only for what the bytes need
     */
    void write(byte[] source, int offset, int length, long limit) {
        long needed = (long) size + length;
        if (needed > data.length) {
            long doubled = 2L * data.length;
            long capacity = Math.clamp(doubled, needed, Math.max(needed, limit));
            data = Arrays.copyOf(data, (int) Math.min(capacity, WebSocketFrameReader.MAX_PAYLOAD));
        }
        System.arraycopy(source, offset, data, size, length);
        size += length;
    }

    /** The bytes held. */
    int size() {
        return size;
    }

    /** The room held: the length of the array. */
    int capacity() {
        return data.length;
    }

    /** The message, in an array of its own length: this buffer's array when it is full, a copy otherwise. */
    ByteBuffer toByteBuffer() {
        return ByteBuffer.wrap(size == data.length ? data : Arrays.copyOf(data, size));
    }
}
