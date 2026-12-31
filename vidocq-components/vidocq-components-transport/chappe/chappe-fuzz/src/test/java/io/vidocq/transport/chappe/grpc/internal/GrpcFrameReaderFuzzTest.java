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
package io.vidocq.transport.chappe.grpc.internal;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * The messages of one call, plain or gzip. They are inflated as the server inflates them, through
 * {@link GzipMessageInputStream} and no further than one byte past the maximum.
 */
class GrpcFrameReaderFuzzTest {

    private static final int MAX_MESSAGE = 65536;

    @FuzzTest(maxDuration = "1m")
    void readMessages(byte[] input) {
        var reader = new GrpcFrameReader(MAX_MESSAGE, compressed -> {
            try (var gzip = new GzipMessageInputStream(new ByteArrayInputStream(compressed))) {
                return gzip.readNBytes(MAX_MESSAGE + 1);
            }
        });
        var body = new ByteArrayInputStream(input);
        try {
            for (var message = reader.readMessage(body); message != null; message = reader.readMessage(body)) {
                assertTrue(message.length <= MAX_MESSAGE, "message past the maximum");
            }
        } catch (IOException _) {
            // the documented refusals: bad flag, too large, truncated, not gzip
        }
    }
}
