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

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import jakarta.json.JsonArray;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;
import jakarta.json.spi.JsonProvider;

import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * What a {@code PATCH} request carries, applied to a fixed document. The first byte chooses between a JSON Patch, a
 * merge patch and a JSON pointer. A request is refused with a {@link JsonException}.
 */
class JsonPatchFuzzTest {

    private static final JsonProvider JSON = JsonProvider.provider();
    private static final JsonObject DOCUMENT = (JsonObject)
            read("{\"a\":[1,{\"b\":\"c\"},[]],\"d\":{\"e~f\":null,\"g/h\":true},\"\":0}");

    @FuzzTest(maxDuration = "1m")
    void apply(byte[] input) {
        if (input.length == 0) {
            return;
        }
        var text = new String(Arrays.copyOfRange(input, 1, input.length), StandardCharsets.UTF_8);
        try {
            switch (Math.floorMod(input[0], 3)) {
                case 0 -> {
                    if (read(text) instanceof JsonArray patch) {
                        // a patch may replace the root by an array (RFC 6902): the result is not typed as the document is
                        JsonStructure document = DOCUMENT;
                        JSON.createPatch(patch).apply(document).getValueType();
                    }
                }
                case 1 -> JSON.createMergePatch(read(text)).apply(DOCUMENT).getValueType();
                default -> JSON.createPointer(text).getValue(DOCUMENT).getValueType();
            }
        } catch (JsonException _) {
            // the documented refusal
        }
    }

    private static JsonValue read(String text) {
        try (var reader = JSON.createReader(new StringReader(text))) {
            return reader.readValue();
        }
    }
}
