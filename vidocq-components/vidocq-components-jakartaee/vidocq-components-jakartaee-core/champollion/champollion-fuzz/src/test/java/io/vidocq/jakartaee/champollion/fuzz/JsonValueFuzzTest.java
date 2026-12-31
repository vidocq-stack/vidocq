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
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;

import jakarta.json.JsonException;
import jakarta.json.JsonValue;
import jakarta.json.spi.JsonProvider;

import com.code_intelligence.jazzer.junit.FuzzTest;

/** The object model: what is read, written back, reads the same. */
class JsonValueFuzzTest {

    private static final JsonProvider JSON = JsonProvider.provider();

    @FuzzTest(maxDuration = "1m")
    void readAndWrite(byte[] input) {
        JsonValue value;
        try (var reader = JSON.createReader(new StringReader(new String(input, StandardCharsets.UTF_8)))) {
            value = reader.readValue();
        } catch (JsonException _) {
            return;
        }
        var text = new StringWriter();
        try (var writer = JSON.createWriter(text)) {
            writer.write(value);
        }
        try (var reader = JSON.createReader(new StringReader(text.toString()))) {
            assertEquals(value, reader.readValue(), "a value written back reads differently");
        }
    }
}
