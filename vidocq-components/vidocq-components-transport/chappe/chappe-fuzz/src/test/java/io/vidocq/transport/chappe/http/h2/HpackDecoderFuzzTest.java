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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Arrays;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * Two header blocks on one decoder, so that the dynamic table left by the first is read by the second. The first byte of
 * the input is the length of the first block. The decoder may only refuse with {@link Http2ConnectionException}, and
 * never hands out a header list larger than its hard limit.
 */
class HpackDecoderFuzzTest {

    private static final int HARD_LIMIT = 65536;

    @FuzzTest(maxDuration = "1m")
    void decode(byte[] input) {
        if (input.length == 0) {
            return;
        }
        int split = Math.min(1 + (input[0] & 0xFF), input.length);
        var decoder = new HpackDecoder(4096, 8192, HARD_LIMIT);
        if (accepts(decoder, Arrays.copyOfRange(input, 1, split))) {
            accepts(decoder, Arrays.copyOfRange(input, split, input.length));
        }
    }

    private static boolean accepts(HpackDecoder decoder, byte[] block) {
        long[] size = {0};
        try {
            decoder.decode(ByteBuffer.wrap(block), (name, value) -> size[0] += name.length() + value.length() + 32L);
        } catch (Http2ConnectionException _) {
            return false;
        }
        assertTrue(size[0] <= HARD_LIMIT, () -> "header list of " + size[0] + " bytes");
        return true;
    }
}
