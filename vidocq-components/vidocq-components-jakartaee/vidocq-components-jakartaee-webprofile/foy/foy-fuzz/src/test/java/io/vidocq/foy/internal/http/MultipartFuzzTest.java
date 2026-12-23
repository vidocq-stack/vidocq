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
package io.vidocq.foy.internal.http;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.code_intelligence.jazzer.junit.FuzzTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code multipart/form-data} body: it gives parts within their limits or is refused, the same way however the
 * network cuts it, and leaves no file behind.
 */
class MultipartFuzzTest {

    private static final MultipartParser.Limits LIMITS = new MultipartParser.Limits(1024, 4096, 64, 8, 512, 8);

    @FuzzTest
    void parse(byte[] input) throws IOException {
        var text = new String(input, java.nio.charset.StandardCharsets.ISO_8859_1);
        MultipartParser.extractBoundary(text);

        assertEquals(read(new ByteArrayInputStream(input)), read(oneByteAtATime(input)));
    }

    /** What the body gives: its parts, or the kind of its refusal. */
    private static List<String> read(InputStream body) throws IOException {
        Path directory = Files.createTempDirectory("foy-fuzz");
        var seen = new ArrayList<String>();
        try (var storage = new PartStorage(directory)) {
            var parts = MultipartParser.parse(body, "B", LIMITS, storage);
            assertTrue(parts.size() <= LIMITS.maxParts());
            for (var part : parts) {
                assertTrue(part.getSize() <= LIMITS.maxFileSize());
                try (var content = part.getInputStream()) {
                    seen.add(part.getName() + '|' + part.getSubmittedFileName() + '|'
                            + java.util.Arrays.hashCode(content.readAllBytes()));
                }
            }
        } catch (IOException | MultipartLimitException refused) {
            seen.add(refused.getClass().getSimpleName());
        }
        try (var left = Files.list(directory)) {
            assertEquals(List.of(), left.toList());
        }
        Files.delete(directory);
        return seen;
    }

    private static InputStream oneByteAtATime(byte[] input) {
        return new FilterInputStream(new ByteArrayInputStream(input)) {
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return super.read(b, off, Math.min(len, 1));
            }

            @Override
            public int available() {
                return 0;
            }
        };
    }
}
