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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import io.vidocq.transport.chappe.fuzz.FragmentedChannel;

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
        var bytes = Arrays.copyOfRange(input, 1, input.length);
        assertEquals(
                transcript(bytes, Integer.MAX_VALUE),
                transcript(bytes, FragmentedChannel.chunkSize(input[0])),
                "the size of the reads changes what is read");
    }

    private static List<String> transcript(byte[] bytes, int chunk) {
        var reader = new Http2FrameReader(
                ByteBuffer.allocate(2 * MAX_FRAME_SIZE).flip(), new FragmentedChannel(bytes, chunk));
        var frames = new ArrayList<String>();
        try {
            while (true) {
                var frame = reader.readFrame(MAX_FRAME_SIZE);
                if (frame == null) { // a PRIORITY frame, skipped
                    frames.add("priority " + reader.priorityError() + " " + reader.priorityStream());
                    continue;
                }
                var seen = frame.getClass().getSimpleName() + " " + frame.streamId() + " " + frame.flags();
                if (frame instanceof Http2Frame.DataFrame data) {
                    assertTrue(data.data().remaining() <= MAX_FRAME_SIZE, "DATA larger than a frame");
                    seen += " " + data.data().remaining() + " " + data.data().hashCode();
                }
                frames.add(seen);
                assertTrue(frames.size() <= bytes.length / FRAME_HEADER_SIZE, "more frames than the input holds");
            }
        } catch (IOException e) {
            // the documented refusals, and the end of the stream
            frames.add(e.getClass().getSimpleName());
        }
        return frames;
    }
}
