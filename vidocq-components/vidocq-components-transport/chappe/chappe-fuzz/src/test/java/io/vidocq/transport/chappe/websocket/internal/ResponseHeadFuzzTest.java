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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Arrays;

import io.vidocq.transport.chappe.api.internal.HeaderFields;
import io.vidocq.transport.chappe.fuzz.FragmentedChannel;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * The head of a server's answer to the WebSocket client's handshake. The first byte of the input is the size of the
 * reads. What is accepted is a status of three digits and valid fields, and no byte after the head is lost.
 */
class ResponseHeadFuzzTest {

    @FuzzTest(maxDuration = "1m")
    void readHead(byte[] input) {
        if (input.length == 0) {
            return;
        }
        var bytes = Arrays.copyOfRange(input, 1, input.length);
        assertEquals(
                transcript(bytes, Integer.MAX_VALUE),
                transcript(bytes, FragmentedChannel.chunkSize(input[0])),
                "the size of the reads changes what is read");
    }

    private static String transcript(byte[] bytes, int chunk) {
        var channel = new FragmentedChannel(bytes, chunk);
        var buffer = ResponseHead.newBuffer();
        try {
            var head = ResponseHead.read(buffer, channel);
            assertTrue(head.status() >= 100 && head.status() <= 999, "status " + head.status());
            for (var field : head.headers()) {
                assertTrue(HeaderFields.isValid(field.name(), field.value()), "an invalid field was accepted");
            }
            int length = buffer.position();
            assertTrue(length <= ResponseHead.MAX_BYTES, "head past its bound");
            assertEquals("\r\n\r\n", new String(bytes, length - 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1));
            for (int i = 0; buffer.hasRemaining(); i++) {
                assertEquals(bytes[length + i], buffer.get(), "a byte after the head changed");
            }
            return length + " " + head.status() + " " + head.headers().size();
        } catch (IOException e) {
            // a malformed or endless head, or the end of the stream
            return e.getClass().getSimpleName();
        }
    }
}
