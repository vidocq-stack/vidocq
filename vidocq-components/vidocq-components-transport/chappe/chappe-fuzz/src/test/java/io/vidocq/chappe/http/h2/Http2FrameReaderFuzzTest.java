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
package io.vidocq.chappe.http.h2;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

import io.vidocq.chappe.fuzz.FragmentedChannel;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * Frames read until the stream ends or is refused. The first byte of the input is the size of the reads. Every frame
 * takes at least its header from the input, and no payload passes the maximum frame size.
 */
class Http2FrameReaderFuzzTest {

    private static final int MAX_FRAME_SIZE = 16384;
    private static final int FRAME_HEADER_SIZE = 9;

    @FuzzTest(maxDuration = "1m")
    void readFrames(byte[] input) {
        if (input.length == 0) {
            return;
        }
        var channel = new FragmentedChannel(Arrays.copyOfRange(input, 1, input.length), 1 + (input[0] & 0x3F));
        var reader =
                new Http2FrameReader(ByteBuffer.allocate(2 * MAX_FRAME_SIZE).flip(), channel);
        int frames = 0;
        try {
            while (true) {
                var frame = reader.readFrame(MAX_FRAME_SIZE);
                assertTrue(++frames <= input.length / FRAME_HEADER_SIZE, "more frames than the input holds");
                if (frame instanceof Http2Frame.DataFrame data) {
                    assertTrue(data.data().remaining() <= MAX_FRAME_SIZE, "DATA larger than a frame");
                }
            }
        } catch (IOException _) {
            // the documented refusals, and the end of the stream
        }
    }
}
