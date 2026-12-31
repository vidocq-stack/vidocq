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

import jakarta.json.JsonException;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261210-108: a number the target cannot hold, or a string that is no number, read where a number is expected,
 * fails with a JSON exception, never a raw {@code NumberFormatException} or {@code ArithmeticException}.
 */
@DisplayName("JSON-B — malformed numbers fail with a JSON exception (BUG-20261210-107, BUG-20261210-108)")
class MalformedNumbersTest {

    public static class Holder {
        public Number number;
        public BigDecimal decimal;
        public double real;
        public int whole;
        public List<Number> numbers;
    }

    private static Jsonb jsonb;

    @BeforeAll
    static void open() {
        jsonb = JsonbBuilder.create();
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
    }

    /** Fails with a {@code JsonbException}, or with the {@code JsonParsingException} of a malformed document. */
    private static void assertJsonFailure(String json, Type type) {
        RuntimeException failure = assertThrows(RuntimeException.class, () -> jsonb.fromJson(json, type));
        assertTrue(failure instanceof JsonbException || failure instanceof JsonException,
                () -> json + " as " + type + " failed with " + failure);
    }

    @ParameterizedTest
    @ValueSource(classes = {Number.class, BigDecimal.class, BigInteger.class, Double.class, double.class,
            Integer.class, int.class, Long.class, Object.class})
    void aNumberOfAnExponentBigDecimalCannotHold(Class<?> type) {
        assertJsonFailure("1e99999999999", type);
        assertJsonFailure("[1e99999999999]", TypeTokens.parameterized(List.class, type.isPrimitive() ? Object.class : type));
    }

    @ParameterizedTest
    @ValueSource(strings = {"number", "decimal", "real", "whole", "numbers"})
    void aMemberOfAnExponentBigDecimalCannotHold(String member) {
        String value = "numbers".equals(member) ? "[1e99999999999]" : "1e99999999999";
        assertJsonFailure("{\"" + member + "\":" + value + "}", Holder.class);
        assertJsonFailure("{\"" + member + "\":" + value + "}", TypeTokens.parameterized(Map.class, String.class,
                Object.class));
    }

    @ParameterizedTest
    @ValueSource(classes = {Number.class, BigDecimal.class, BigInteger.class, Double.class, Integer.class,
            Long.class})
    void aStringThatIsNoNumber(Class<?> type) {
        assertJsonFailure("\"abc\"", type);
        assertJsonFailure("[\"abc\"]", TypeTokens.parameterized(List.class, type));
    }

    @ParameterizedTest
    @ValueSource(classes = {java.util.OptionalInt.class, java.util.OptionalLong.class, java.util.OptionalDouble.class})
    void anOptionalNumberOfAStringOrAnObject(Class<?> type) {
        assertThrows(JsonbException.class, () -> jsonb.fromJson("\"abc\"", type));
        assertThrows(JsonbException.class, () -> jsonb.fromJson("{}", type));
    }

    @ParameterizedTest
    @ValueSource(classes = {int[].class, long[].class, double[].class, short[].class, float[].class, byte[].class})
    void anArrayOfPrimitiveNumbersHoldingNoNumber(Class<?> type) {
        assertThrows(JsonbException.class, () -> jsonb.fromJson("[1,\"abc\"]", type));
        assertThrows(JsonbException.class, () -> jsonb.fromJson("[1,null]", type));
        assertThrows(JsonbException.class, () -> jsonb.fromJson("[[1]]", type));
        assertEquals(2, java.lang.reflect.Array.getLength(jsonb.fromJson("[1,2]", type)));
    }

    /** BUG-20261210-116: an element of the wrong shape in a {@code boolean[]} or a {@code char[]}. */
    @ParameterizedTest
    @ValueSource(strings = {"[\"x\"]", "[null]", "[{}]", "[1]", "[[true]]"})
    void anArrayOfBooleansHoldingAnotherValue(String json) {
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, boolean[].class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[null]", "[{}]", "[true]", "[[\"a\"]]"})
    void anArrayOfCharsHoldingAnotherValue(String json) {
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, char[].class));
    }

    @Test
    void anArrayOfBooleansOrCharsIsStillRead() {
        assertEquals(2, jsonb.fromJson("[true,false]", boolean[].class).length);
        assertEquals('a', jsonb.fromJson("[\"abc\",7]", char[].class)[0]);
        assertEquals('7', jsonb.fromJson("[\"abc\",7]", char[].class)[1]);
    }

    @Test
    void anOptionalNumberIsStillRead() {
        assertEquals(java.util.OptionalInt.of(7), jsonb.fromJson("7", java.util.OptionalInt.class));
        assertEquals(java.util.OptionalLong.empty(), jsonb.fromJson("null", java.util.OptionalLong.class));
        assertEquals(java.util.OptionalDouble.of(1.5), jsonb.fromJson("1.5", java.util.OptionalDouble.class));
    }

    @Test
    void aMemberStringThatIsNoNumber() {
        assertJsonFailure("{\"number\":\"abc\"}", Holder.class);
        assertJsonFailure("{\"numbers\":[\"abc\"]}", Holder.class);
    }

    public static class Formatted {
        @jakarta.json.bind.annotation.JsonbNumberFormat("#0.##")
        public BigInteger count;
        @jakarta.json.bind.annotation.JsonbNumberFormat("#0.##")
        public BigDecimal amount;
    }

    @Test
    void aFormattedNumberABigIntegerOrABigDecimalCannotHold() {
        assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"count\":\"1.5\"}", Formatted.class));
        assertThrows(JsonbException.class, () -> jsonb.fromJson("{\"amount\":\"∞\"}", Formatted.class));
        assertEquals(BigInteger.TWO, jsonb.fromJson("{\"count\":\"2\"}", Formatted.class).count);
    }

    @Test
    void aNumberAsAStringIsStillRead() {
        assertEquals(new BigDecimal("12.5"), jsonb.fromJson("\"12.5\"", Number.class));
        assertEquals(new BigDecimal("1E+2147483647"), jsonb.fromJson("1e2147483647", BigDecimal.class));
    }
}
