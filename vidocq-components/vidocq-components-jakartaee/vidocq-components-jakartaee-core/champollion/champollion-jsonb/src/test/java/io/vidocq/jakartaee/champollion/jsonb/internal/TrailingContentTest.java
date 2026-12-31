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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import jakarta.json.Json;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbException;
import jakarta.json.stream.JsonParser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * BUG-20261223-71: {@code fromJson} refuses, with a {@code JsonbException}, content after the value it reads; it read
 * the value and ignored the rest, a trailing {@code }} included. JSON-P's parser, which a caller may use to read one
 * value of a longer stream, keeps its contract: it reports trailing content only when asked for another event.
 */
@DisplayName("JSON-B — fromJson refuses content after the value (BUG-20261223-71)")
class TrailingContentTest {

    public record QuoteInput(String postalCode, int weightGrams, int maxDeliveryDays) {}

    private static final String QUOTE = "{\"postalCode\":\"80331\",\"weightGrams\":1800,\"maxDeliveryDays\":2}";

    private static Jsonb jsonb;

    @BeforeAll
    static void open() {
        jsonb = JsonbBuilder.create();
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"}", "x", "{}", "1", ",", "]", " }", "\n{\"a\":1}"})
    void contentAfterTheValueIsRefused(String trailing) {
        String json = QUOTE + trailing;
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, QuoteInput.class));
        var reader = new StringReader(json);
        assertThrows(JsonbException.class, () -> jsonb.fromJson(reader, QuoteInput.class));
        var stream = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
        assertThrows(JsonbException.class, () -> jsonb.fromJson(stream, QuoteInput.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1 2", "\"a\"\"b\"", "[1]]", "null null", "{}{}", "true false"})
    void contentAfterAValueOfAnyTypeIsRefused(String json) {
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, Object.class));
    }

    @Test
    void contentAfterTheValueOfALongStreamIsRefused() {
        // Past the buffer of the stream path: the streaming parser reads it.
        String json = "[" + "1,".repeat(40_000) + "1]}";
        var stream = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
        assertThrows(JsonbException.class, () -> jsonb.fromJson(stream, int[].class));
    }

    @Test
    void whitespaceAfterTheValueIsStillRead() {
        assertEquals(new QuoteInput("80331", 1800, 2), jsonb.fromJson(QUOTE + " \n\t\r ", QuoteInput.class));
        assertEquals(List.of(1), jsonb.fromJson(new StringReader("[1]\n"), List.class));
        assertEquals(Map.of(), jsonb.fromJson(new ByteArrayInputStream("{} ".getBytes(StandardCharsets.UTF_8)),
                Map.class));
    }

    @Test
    void theNextReadOfTheSameJsonbIsNotAffected() {
        assertThrows(JsonbException.class, () -> jsonb.fromJson(QUOTE + "}", QuoteInput.class));
        assertEquals(new QuoteInput("80331", 1800, 2), jsonb.fromJson(QUOTE, QuoteInput.class));
    }

    @Test
    void aParserStillReadsTheFirstValueOfAStream() {
        try (JsonParser parser = Json.createParser(new StringReader("{\"a\":1} {\"b\":2}"))) {
            assertEquals(JsonParser.Event.START_OBJECT, parser.next());
            assertEquals(Map.of("a", Json.createValue(1)), parser.getObject());
        }
    }
}
