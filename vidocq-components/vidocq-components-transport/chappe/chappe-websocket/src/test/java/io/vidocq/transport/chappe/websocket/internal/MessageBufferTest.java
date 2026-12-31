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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;

/** The buffer a fragmented message is assembled in never holds more room than the message's limit. */
class MessageBufferTest {

    private static final int LIMIT = 1024 * 1024;

    @Test
    void growthStopsAtTheLimitWhateverTheOrderOfTheFragments() {
        var buffer = new MessageBuffer(1);
        buffer.write(new byte[1], 0, 1, LIMIT);
        buffer.write(new byte[LIMIT / 2], 0, LIMIT / 2, LIMIT);
        buffer.write(new byte[1], 0, 1, LIMIT);

        assertEquals(LIMIT / 2 + 2, buffer.size());
        assertTrue(buffer.capacity() <= LIMIT, "capacity " + buffer.capacity() + " past the limit " + LIMIT);
    }

    @Test
    void aMessageOfExactlyTheLimitFits() {
        var buffer = new MessageBuffer(10);
        int written = 0;
        for (int chunk = 10; written < LIMIT; chunk = Math.min(chunk * 3, LIMIT - written)) {
            buffer.write(new byte[chunk], 0, chunk, LIMIT);
            written += chunk;
            assertTrue(buffer.capacity() <= LIMIT, "capacity " + buffer.capacity() + " after " + written);
        }

        assertEquals(LIMIT, buffer.size());
        assertEquals(LIMIT, buffer.capacity());
    }

    /** A limit lowered below what is held does not shrink the buffer, nor refuse what the reader already accepted. */
    @Test
    void theRoomNeededIsAlwaysGranted() {
        var buffer = new MessageBuffer(8);
        buffer.write(new byte[8], 0, 8, 100);
        buffer.write(new byte[8], 0, 8, 4);

        assertEquals(16, buffer.size());
    }

    @Test
    void emptyFragmentsCostNothing() {
        var buffer = new MessageBuffer(0);
        for (int i = 0; i < 1000; i++) buffer.write(new byte[0], 0, 0, LIMIT);

        assertEquals(0, buffer.size());
        assertEquals(0, buffer.capacity());
    }

    // The test is about the backing array itself: that it holds the message and nothing else.
    @SuppressWarnings("ByteBufferBackingArray")
    @Test
    void theMessageIsExactlyWhatWasWritten() {
        var buffer = new MessageBuffer(2);
        buffer.write(new byte[] {1, 2, 9}, 1, 2, LIMIT);
        buffer.write(new byte[] {3, 4}, 0, 2, LIMIT);

        ByteBuffer message = buffer.toByteBuffer();

        assertEquals(0, message.position());
        var bytes = new byte[message.remaining()];
        message.get(bytes);
        assertArrayEquals(new byte[] {2, 9, 3, 4}, bytes);
        assertEquals(4, message.array().length, "the array of the message holds the message and nothing else");
    }

    @Test
    void aFullBufferHandsOverItsArrayWithoutACopy() {
        var buffer = new MessageBuffer(4);
        buffer.write(new byte[] {1, 2, 3, 4}, 0, 4, LIMIT);

        assertSame(buffer.toByteBuffer().array(), buffer.toByteBuffer().array());
    }
}
