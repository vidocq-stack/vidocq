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
package io.vidocq.jakartaee.champollion.jsonp.internal;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonNumber;
import jakarta.json.JsonReader;
import jakarta.json.stream.JsonParser;
import jakarta.json.stream.JsonParsingException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * BUG-20261210-107: a JSON number whose exponent a {@code BigDecimal} cannot hold is refused with a
 * {@link JsonParsingException}, not a raw {@code NumberFormatException}; a number whose trailing zeros cannot be
 * dropped has a hash code.
 */
@DisplayName("JSON-P — numbers out of the range of BigDecimal (BUG-20261210-107)")
class NumberRangeTest {

    /** The first event of each way to parse {@code json}: String mode, Reader, InputStream. */
    private static void forEachSource(String json, Consumer<JsonParser> check) {
        check.accept(new ChampollionJsonParser(json));
        check.accept(Json.createParser(new StringReader(json)));
        check.accept(Json.createParser(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e99999999999", "1E-99999999999", "-1.5e+99999999999", "1e2147483649",
            "0.1e-2147483647"})
    void theParserRefusesANumberBigDecimalCannotHold(String literal) {
        forEachSource("[" + literal + "]", p -> {
            p.next();
            assertEquals(JsonParser.Event.VALUE_NUMBER, p.next());
            assertEquals(literal, p.getString(), "the text of the number is still given");
            assertThrows(JsonParsingException.class, p::getBigDecimal);
            assertThrows(JsonParsingException.class, p::getLong);
            assertThrows(JsonParsingException.class, p::getInt);
            assertThrows(JsonParsingException.class, p::getValue);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e99999999999", "1e2147483649"})
    void theObjectModelRefusesANumberBigDecimalCannotHold(String literal) {
        try (JsonReader reader = Json.createReader(new StringReader("{\"a\":[" + literal + "]}"))) {
            assertThrows(JsonParsingException.class, reader::readObject);
        }
        forEachSource("{\"a\":" + literal + "}", p -> {
            p.next();
            assertThrows(JsonParsingException.class, p::getObject);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e2147483647", "1e2147483648", "1e-2147483647", "1e0000000000000000005", "12345678901234567890",
            "-12345678901234", "1.5e999999999"})
    void aNumberBigDecimalHoldsIsRead(String literal) {
        BigDecimal expected = new BigDecimal(literal);
        forEachSource("[" + literal + "]", p -> {
            p.next();
            p.next();
            assertEquals(expected, p.getBigDecimal());
        });
        try (JsonReader reader = Json.createReader(new StringReader("[" + literal + "]"))) {
            assertEquals(expected, reader.readArray().getJsonNumber(0).bigDecimalValue());
        }
    }

    @Test
    void aNumberWhoseZerosCannotBeDroppedHasAHashCode() {
        JsonNumber hundred = (JsonNumber) Json.createReader(new StringReader("[100e2147483647]")).readArray().get(0);
        JsonNumber thousand = ChampollionJsonNumber.of(new BigDecimal("1000e2147483646"));
        assertEquals(hundred, thousand);
        assertEquals(hundred.hashCode(), thousand.hashCode(), "equal numbers have the same hash code");
        assertNotEquals(hundred, ChampollionJsonNumber.of(new BigDecimal("200e2147483647")));
        JsonArray array = Json.createArrayBuilder().add(hundred).build();
        assertFalse(array.isEmpty());
        assertEquals(array.hashCode(), Json.createArrayBuilder().add(thousand).build().hashCode());
        assertEquals(ChampollionJsonNumber.of(10).hashCode(), ChampollionJsonNumber.of(new BigDecimal("1.0e1")).hashCode());
    }
}
