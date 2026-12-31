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
package io.vidocq.jakartaee.champollion.fuzz;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import jakarta.json.spi.JsonProvider;

import io.vidocq.jakartaee.champollion.jsonp.internal.ChampollionJsonParser;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * The streaming parser. The first byte of an input is the size of the reads. A document is refused with a
 * {@link jakarta.json.JsonException}.
 */
class JsonParserFuzzTest {

    private static final JsonProvider JSON = JsonProvider.provider();

    /** A text read from a {@code String} and read from a {@code Reader} are two tokenizers: they must agree. */
    @FuzzTest(maxDuration = "1m")
    void parseText(byte[] input) {
        if (input.length == 0) {
            return;
        }
        var text = new String(input, 1, input.length - 1, StandardCharsets.UTF_8);
        int chunk = ChunkedReader.chunkSize(input[0]);
        assertEquals(
                Events.of(() -> new ChampollionJsonParser(text)),
                Events.of(() -> JSON.createParser(new ChunkedReader(new StringReader(text), chunk))),
                "a String and a Reader of the same text read differently");
    }

    /** Bytes, the encoding detected: the size of the reads changes nothing. */
    @FuzzTest(maxDuration = "1m")
    void parseBytes(byte[] input) {
        if (input.length == 0) {
            return;
        }
        var bytes = Arrays.copyOfRange(input, 1, input.length);
        int chunk = ChunkedReader.chunkSize(input[0]);
        assertEquals(
                Events.of(() -> JSON.createParser(new ChunkedInputStream(bytes, Integer.MAX_VALUE))),
                Events.of(() -> JSON.createParser(new ChunkedInputStream(bytes, chunk))),
                "the size of the reads changes what is read");
    }
}
