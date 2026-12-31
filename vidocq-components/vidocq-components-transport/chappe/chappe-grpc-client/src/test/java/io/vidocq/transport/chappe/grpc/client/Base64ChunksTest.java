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
package io.vidocq.transport.chappe.grpc.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import org.junit.jupiter.api.Test;

/** The text-mode decoder of {@link GrpcWebClient}, fed with every split of a body into chunks. */
class Base64ChunksTest {

    /** Three segments with their padding: "==", "=" and none. */
    private static final String[] SEGMENTS = {"a", "bc", "def"};

    @Test
    void paddedSegmentsAreDecodedWhereverTheChunksEnd() {
        byte[] wire = wire(SEGMENTS);
        byte[] expected = "abcdef".getBytes(StandardCharsets.US_ASCII);
        for (int first = 0; first <= wire.length; first++) {
            for (int second = first; second <= wire.length; second++) {
                var out = new ByteArrayOutputStream();
                var chunks = new GrpcWebClient.Base64Chunks();
                chunks.decode(Arrays.copyOfRange(wire, 0, first), out);
                chunks.decode(Arrays.copyOfRange(wire, first, second), out);
                chunks.decode(Arrays.copyOfRange(wire, second, wire.length), out);
                chunks.finish(out);
                assertArrayEquals(expected, out.toByteArray(), "split at " + first + " and " + second);
            }
        }
    }

    @Test
    void aLastSegmentWithoutPaddingIsDecodedAtTheEnd() {
        var out = new ByteArrayOutputStream();
        var chunks = new GrpcWebClient.Base64Chunks();
        chunks.decode("YQ==Yg".getBytes(StandardCharsets.US_ASCII), out);
        assertEquals(1, out.size(), "a partial quad waits for the end of the body");
        chunks.finish(out);
        assertArrayEquals("ab".getBytes(StandardCharsets.US_ASCII), out.toByteArray());
    }

    @Test
    void aLineBreakIsNotBase64() {
        var out = new ByteArrayOutputStream();
        var chunks = new GrpcWebClient.Base64Chunks();
        byte[] body = "YWJj\r\nZGVm".getBytes(StandardCharsets.US_ASCII);
        assertThrows(IllegalArgumentException.class, () -> chunks.decode(body, out));
    }

    @Test
    void aSingleCharacterLeftAtTheEndIsNotBase64() {
        var out = new ByteArrayOutputStream();
        var chunks = new GrpcWebClient.Base64Chunks();
        chunks.decode("YWJjZ".getBytes(StandardCharsets.US_ASCII), out);
        assertThrows(IllegalArgumentException.class, () -> chunks.finish(out));
    }

    private static byte[] wire(String... segments) {
        var out = new ByteArrayOutputStream();
        for (String segment : segments) {
            out.writeBytes(Base64.getEncoder().encode(segment.getBytes(StandardCharsets.US_ASCII)));
        }
        return out.toByteArray();
    }
}
