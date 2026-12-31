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
package io.vidocq.transport.chappe.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import io.vidocq.transport.chappe.fuzz.FragmentedChannel;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * A chunked body, its trailers included. The first byte of the input is the size of the reads. A body is refused with an
 * {@link IOException} and never delivers more than its limit.
 */
class ChunkedInputStreamFuzzTest {

    private static final int MAX_BODY = 65536;

    @FuzzTest(maxDuration = "1m")
    void readChunked(byte[] input) {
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
        var channel = new FragmentedChannel(bytes, chunk);
        var buffer = ByteBuffer.allocate(16 * 1024).flip();
        var seen = new ArrayList<String>();
        var content = new ByteArrayOutputStream();
        try (var body = new ChunkedInputStream(
                buffer, channel, trailers -> trailers.forEach(t -> seen.add(t.name() + ":" + t.value())), MAX_BODY)) {
            var sink = new byte[512];
            for (int n = body.read(sink); n >= 0; n = body.read(sink)) {
                assertTrue(n > 0, "a read of a chunked body made no progress");
                content.write(sink, 0, n);
                assertTrue(content.size() <= MAX_BODY, "more bytes than the limit of the body");
            }
            seen.add("end " + content.size() + " " + Arrays.hashCode(content.toByteArray()));
        } catch (IOException e) {
            // the documented refusals: malformed framing, too large a body, truncation
            seen.add("refused " + e.getClass().getSimpleName());
        }
        return seen;
    }
}
