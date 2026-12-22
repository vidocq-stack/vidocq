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
package io.vidocq.chappe.http;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

import io.vidocq.chappe.fuzz.FragmentedChannel;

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
        var channel = new FragmentedChannel(Arrays.copyOfRange(input, 1, input.length), 1 + (input[0] & 0x3F));
        var buffer = ByteBuffer.allocate(16 * 1024).flip();
        long total = 0;
        try (var body = new ChunkedInputStream(buffer, channel, _ -> {}, MAX_BODY)) {
            var sink = new byte[512];
            for (int n = body.read(sink); n >= 0; n = body.read(sink)) {
                assertTrue(n > 0, "a read of a chunked body made no progress");
                total += n;
                assertTrue(total <= MAX_BODY, "more bytes than the limit of the body");
            }
        } catch (IOException _) {
            // the documented refusals: malformed framing, too large a body, truncation
        }
    }
}
