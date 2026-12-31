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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The head of the server's answer to the handshake, which a hostile server writes as it likes. */
class ResponseHeadTest {

    @ParameterizedTest
    @ValueSource(ints = {1, 3, 4096})
    void theHeadIsReadAndTheBytesAfterItAreLeftToTheFrames(int chunk) throws IOException {
        var buffer = ResponseHead.newBuffer();
        var channel = new Chunks(
                "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nX-Two:  a \r\nx-two: b\r\nX-Empty:\r\n\r\n\u0081\u0001x",
                chunk);

        var head = ResponseHead.read(buffer, channel);

        assertEquals(101, head.status());
        assertEquals(List.of("a", "b"), head.headers().all("X-Two"));
        assertEquals("", head.headers().firstOrNull("X-Empty"));
        while (buffer.remaining() < 3) {
            buffer.compact();
            channel.read(buffer);
            buffer.flip();
        }
        assertEquals((byte) 0x81, buffer.get());
    }

    @Test
    void aReasonIsOptional() throws IOException {
        assertEquals(403, read("HTTP/1.1 403\r\n\r\n").status());
        assertEquals(403, read("HTTP/1.1 403 \r\n\r\n").status());
        assertEquals(500, read("HTTP/1.0 500 Oops\r\n\r\n").status());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "SSH-2.0-secret\r\n\r\n",
                "HTTP/2 101 secret\r\n\r\n",
                "HTTP/1.1 1010 secret\r\n\r\n",
                "HTTP/1.1 1x1 secret\r\n\r\n",
                "HTTP/1.1 099 secret\r\n\r\n",
                "HTTP/1.1  101 secret\r\n\r\n",
                "HTTP/1.1 101secret\r\n\r\n",
                "HTTP/1.1 101 se\u0000cret\r\n\r\n",
                "HTTP/1.1 101 OK\r\nsecret\r\n\r\n",
                "HTTP/1.1 101 OK\r\n: secret\r\n\r\n",
                "HTTP/1.1 101 OK\r\nsecret : a\r\n\r\n",
                "HTTP/1.1 101 OK\r\nA: b\r\n secret\r\n\r\n",
                "HTTP/1.1 101 OK\r\nA: b\nsecret: c\r\n\r\n",
                "HTTP/1.1 101 OK\r\nA: b\rsecret\r\n\r\n",
                "\r\n\r\n"
            })
    void aMalformedHeadIsRefusedWithoutBeingQuoted(String wire) {
        var refused = assertThrows(IOException.class, () -> read(wire));

        assertFalse(refused.getMessage().contains("secret"), refused.getMessage());
        assertTrue(refused.getMessage().contains("not an HTTP/1.1 response"), refused.getMessage());
    }

    @Test
    void anEndOfStreamInsideTheHeadIsSaid() {
        assertThrows(EOFException.class, () -> read("HTTP/1.1 101 OK\r\nUpgrade: web"));
        assertThrows(EOFException.class, () -> read(""));
    }

    /** A server that never ends its head costs 16 KiB, not more. */
    @Test
    void anEndlessHeadIsRefusedPastItsBound() {
        var channel = new Chunks("HTTP/1.1 101 OK\r\n" + "A: b\r\n".repeat(100_000), 1000);

        var buffer = ResponseHead.newBuffer();

        var refused = assertThrows(IOException.class, () -> ResponseHead.read(buffer, channel));

        assertTrue(refused.getMessage().contains("16384"), refused.getMessage());
        assertTrue(channel.sent <= 17_000, channel.sent + " bytes read");
    }

    private static ResponseHead read(String wire) throws IOException {
        return ResponseHead.read(ResponseHead.newBuffer(), new Chunks(wire, 7));
    }

    /** One byte per char, a few at a time, then the end of the stream. */
    private static final class Chunks implements ReadableByteChannel {
        private final byte[] bytes;
        private final int chunk;
        private int sent;

        Chunks(String wire, int chunk) {
            this.bytes = wire.getBytes(StandardCharsets.ISO_8859_1);
            this.chunk = chunk;
        }

        @Override
        public int read(ByteBuffer dst) {
            int n = Math.min(Math.min(chunk, dst.remaining()), bytes.length - sent);
            if (n == 0) return sent == bytes.length ? -1 : 0;
            dst.put(bytes, sent, n);
            sent += n;
            return n;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // nothing to close
        }
    }
}
