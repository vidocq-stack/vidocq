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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.util.Arrays;
import java.util.HashSet;

import io.vidocq.transport.chappe.websocket.CloseCodes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The frame codec in the role of a client (RFC 6455 §5.1): it masks what it sends, and refuses a masked frame. */
class WebSocketClientCodecTest {

    /** The sizes around each length encoding, and around the slices a long payload is masked in. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 7, 8, 125, 126, 16_369, 16_370, 16_376, 16_384, 65_535, 65_536, 100_003})
    void aMaskedFrameIsReadBackByTheServer(int size) throws IOException {
        var payload = payload(size);

        var wire = masked(true, WebSocketFrame.OP_BINARY, ByteBuffer.wrap(payload));

        var frame = readAs(WebSocketRole.SERVER, wire);
        assertEquals(WebSocketFrame.OP_BINARY, frame.opcode());
        assertTrue(frame.fin());
        assertArrayEquals(payload, bytes(frame.payload()));
    }

    @Test
    void aFragmentKeepsItsFinBit() throws IOException {
        var wire = masked(false, WebSocketFrame.OP_TEXT, ByteBuffer.wrap(payload(3)));

        assertFalse(readAs(WebSocketRole.SERVER, wire).fin());
    }

    /** The caller's bytes are left as they were, and its buffer is consumed, as the server's write consumes it. */
    @Test
    void theApplicationsBufferIsNotModified() throws IOException {
        var payload = payload(40_000);
        var backing = payload.clone();
        var buffer = ByteBuffer.wrap(backing, 5, 39_990);

        var wire = masked(true, WebSocketFrame.OP_BINARY, buffer);

        assertArrayEquals(payload, backing);
        assertFalse(buffer.hasRemaining());
        assertArrayEquals(
                Arrays.copyOfRange(payload, 5, 39_995),
                bytes(readAs(WebSocketRole.SERVER, wire).payload()));
    }

    @Test
    void aReadOnlyOrDirectBufferIsSent() throws IOException {
        var payload = payload(1_000);
        var direct = ByteBuffer.allocateDirect(1_000).put(payload).flip();

        assertArrayEquals(
                payload,
                bytes(readAs(WebSocketRole.SERVER, masked(true, WebSocketFrame.OP_BINARY, direct))
                        .payload()));
        assertArrayEquals(
                payload,
                bytes(readAs(
                                WebSocketRole.SERVER,
                                masked(
                                        true,
                                        WebSocketFrame.OP_BINARY,
                                        ByteBuffer.wrap(payload).asReadOnlyBuffer()))
                        .payload()));
    }

    /** RFC 6455 §5.3: a fresh key for each frame, which nobody can predict. */
    @Test
    void eachFrameHasItsOwnKey() throws IOException {
        var keys = new HashSet<ByteBuffer>();
        for (int i = 0; i < 100; i++) {
            var wire = masked(true, WebSocketFrame.OP_BINARY, ByteBuffer.wrap(payload(10)));
            keys.add(ByteBuffer.wrap(Arrays.copyOfRange(wire, 2, 6)));
        }
        assertTrue(keys.size() > 95, keys.size() + " different keys for 100 frames");
    }

    @Test
    void anUnmaskedFrameOfTheServerIsRead() throws IOException {
        var out = new ByteArrayOutputStream();
        var payload = payload(70_000);
        WebSocketFrameWriter.writeFrame(Channels.newChannel(out), WebSocketFrame.OP_BINARY, ByteBuffer.wrap(payload));

        assertArrayEquals(
                payload, bytes(readAs(WebSocketRole.CLIENT, out.toByteArray()).payload()));
    }

    /** RFC 6455 §5.1: a client closes the connection when it detects a masked frame. */
    @Test
    void aMaskedFrameOfTheServerIsRefused() throws IOException {
        var wire = masked(true, WebSocketFrame.OP_TEXT, ByteBuffer.wrap(payload(3)));

        var refused = assertThrows(WebSocketProtocolException.class, () -> readAs(WebSocketRole.CLIENT, wire));

        assertEquals(CloseCodes.PROTOCOL_ERROR, refused.closeCode());
        assertTrue(refused.getMessage().contains("Server frame"), refused.getMessage());
    }

    @Test
    void anUnmaskedFrameOfAClientIsStillRefusedByTheServer() throws IOException {
        var out = new ByteArrayOutputStream();
        WebSocketFrameWriter.writeFrame(Channels.newChannel(out), WebSocketFrame.OP_TEXT, ByteBuffer.wrap(payload(3)));

        var wire = out.toByteArray();

        var refused = assertThrows(WebSocketProtocolException.class, () -> readAs(WebSocketRole.SERVER, wire));

        assertEquals(CloseCodes.PROTOCOL_ERROR, refused.closeCode());
    }

    private static byte[] masked(boolean fin, int opcode, ByteBuffer payload) throws IOException {
        var out = new ByteArrayOutputStream();
        WebSocketFrameWriter.writeMaskedFrame(new ShortWrites(out), fin, opcode, payload);
        return out.toByteArray();
    }

    private static WebSocketFrame readAs(WebSocketRole role, byte[] wire) throws IOException {
        var channel = Channels.newChannel(new ByteArrayInputStream(wire));
        return new WebSocketFrameReader(1 << 20, role)
                .readFrame(ByteBuffer.allocate(4096).flip(), channel);
    }

    private static byte[] payload(int size) {
        var payload = new byte[size];
        for (int i = 0; i < size; i++) payload[i] = (byte) (i * 31 + 7);
        return payload;
    }

    private static byte[] bytes(ByteBuffer buffer) {
        var bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    /** A channel that takes a few bytes at a time, as a socket whose buffer is full does. */
    private record ShortWrites(ByteArrayOutputStream out) implements WritableByteChannel {

        @Override
        public int write(ByteBuffer src) {
            int n = Math.min(src.remaining(), 1_001);
            for (int i = 0; i < n; i++) out.write(src.get());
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
