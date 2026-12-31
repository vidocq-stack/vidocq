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
package io.vidocq.jakartaee.foy.internal.http;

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

    private static final MultipartParser.Limits LIMITS = new MultipartParser.Limits(64, 1024, 16, 4, 128, 4);

    @FuzzTest
    void parse(byte[] input) throws IOException {
        var text = new String(input, java.nio.charset.StandardCharsets.ISO_8859_1);
        boundary(text);
        boundary("multipart/form-data; " + text);

        List<String> atOnce = read(new ByteArrayInputStream(input));
        List<String> byteByByte = read(oneByteAtATime(input));
        // Which refusal a body over several limits gets depends on where the reads fall; whether it is refused not.
        if (atOnce != null || byteByByte != null) {
            assertEquals(atOnce, byteByByte);
        }
    }

    private static void boundary(String contentType) {
        String boundary = MultipartParser.extractBoundary(contentType);
        if (boundary != null) {
            assertTrue(!boundary.isEmpty() && boundary.length() <= 70 && !boundary.endsWith(" "), boundary);
            assertTrue(boundary.matches("[0-9A-Za-z'()+_,./:=? -]+"), boundary);
        }
    }

    /** The parts of an accepted body, {@code null} for a refused one. */
    private static List<String> read(InputStream body) throws IOException {
        Path directory = Files.createTempDirectory("foy-fuzz");
        List<String> seen = new ArrayList<>();
        try (var storage = new PartStorage(directory)) {
            try {
                var parts = MultipartParser.parse(body, "B", LIMITS, storage);
                assertTrue(parts.size() <= LIMITS.maxParts());
                for (var part : parts) {
                    assertTrue(part.getSize() <= LIMITS.maxFileSize());
                    String fileName = part.getSubmittedFileName();
                    assertTrue(fileName == null || fileName.chars().noneMatch(c -> c != '\t' && Character.isISOControl(c)
                            && c < 0x80), fileName);
                    try (var content = part.getInputStream()) {
                        seen.add(part.getName() + '|' + fileName + '|'
                                + java.util.Arrays.hashCode(content.readAllBytes()));
                    }
                }
            } catch (IOException | MultipartLimitException _) {
                seen = null;
                // Before the storage closes and deletes what it owns: a refusal leaves nothing by itself.
                assertEquals(List.of(), files(directory));
            }
        }
        assertEquals(List.of(), files(directory));
        Files.delete(directory);
        return seen;
    }

    private static List<Path> files(Path directory) throws IOException {
        try (var left = Files.list(directory)) {
            return left.toList();
        }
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
