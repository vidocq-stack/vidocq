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

import io.vidocq.jakartaee.champollion.jsonb.spi.JsonbLeaf;
import jakarta.json.Json;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.annotation.JsonbNumberFormat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.StringReader;
import java.util.List;
import java.util.OptionalInt;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-20261223-70: the runtime binding refuses, with a {@code JsonbException}, a number an integral type cannot hold,
 * or a number with a fraction, as the generated readers do; it kept the low-order bits ({@code 4294969096} read as
 * {@code 1800} into an {@code int}) or dropped the fraction.
 */
@DisplayName("JSON-B — a number out of an integral type's range is refused (BUG-20261223-70)")
class IntegralRangeTest {

    public static class Quote {
        public String postalCode;
        public int weightGrams;
        public Integer maxDeliveryDays;
        public long l;
        public Long boxedLong;
        public short s;
        public Short boxedShort;
        public byte b;
        public Byte boxedByte;
        public char c;
        public Character boxedChar;
        public List<Integer> li;
        public OptionalInt oi;
        public OptionalLong ol;
        public int[] is;
        public long[] ls;
        public short[] ss;
        public byte[] bs;
        @JsonbNumberFormat("#")
        public int formatted;
    }

    public record QuoteInput(String postalCode, int weightGrams, int maxDeliveryDays) {}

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
    @ValueSource(strings = {
            "{\"weightGrams\":4294969096}", "{\"weightGrams\":2147483648}", "{\"weightGrams\":-2147483649}",
            "{\"weightGrams\":18446744073709553416}", "{\"weightGrams\":1.5}", "{\"weightGrams\":1e10}",
            "{\"weightGrams\":1e-1}", "{\"weightGrams\":1e99999}",
            "{\"maxDeliveryDays\":4294969096}", "{\"maxDeliveryDays\":0.5}",
            "{\"l\":9223372036854775808}", "{\"l\":-9223372036854775809}", "{\"l\":18446744073709553416}",
            "{\"l\":0.5}", "{\"boxedLong\":9223372036854775808}",
            "{\"s\":32768}", "{\"s\":-32769}", "{\"s\":65541}", "{\"s\":2.5}", "{\"boxedShort\":32768}",
            "{\"b\":128}", "{\"b\":-129}", "{\"b\":257}", "{\"b\":0.1}", "{\"boxedByte\":128}",
            "{\"li\":[4294969096]}", "{\"oi\":4294969096}", "{\"ol\":9223372036854775808}", "{\"ol\":1.5}",
            "{\"is\":[1,4294969096]}", "{\"is\":[1.5]}", "{\"ls\":[18446744073709553416]}", "{\"ss\":[32768]}",
            "{\"bs\":[128]}", "{\"bs\":[-129]}", "{\"formatted\":\"4294969096\"}", "{\"formatted\":4294969096}"})
    void aNumberOutOfTheRangeOfItsTypeIsRefused(String json) {
        assertThrows(JsonbException.class, () -> jsonb.fromJson(json, Quote.class));
    }

    @Test
    void theRecordOfTheReportIsRefused() {
        var e = assertThrows(JsonbException.class, () -> jsonb.fromJson(
                "{\"postalCode\":\"80331\",\"weightGrams\":4294969096,\"maxDeliveryDays\":2}", QuoteInput.class));
        assertTrue(e.getMessage().contains("int"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(classes = {int.class, Integer.class, long.class, Long.class, short.class, Short.class, byte.class,
            Byte.class, OptionalInt.class, OptionalLong.class})
    void aTopLevelNumberOutOfRangeIsRefused(Class<?> type) {
        assertThrows(JsonbException.class, () -> jsonb.fromJson("18446744073709553416", type));
        assertThrows(JsonbException.class, () -> jsonb.fromJson("1.5", type));
    }

    @Test
    void theBoundsAndIntegralNumbersWrittenWithAFractionOrAnExponentAreStillRead() {
        Quote q = jsonb.fromJson("{\"weightGrams\":2147483647,\"maxDeliveryDays\":-2147483648,"
                + "\"l\":-9223372036854775808,\"boxedLong\":9223372036854775807,\"s\":32767,\"boxedShort\":-32768,"
                + "\"b\":-128,\"boxedByte\":127,\"li\":[1.0],\"oi\":1e2,\"ol\":-0,\"is\":[1,2.50e1],"
                + "\"ls\":[9223372036854775807],\"ss\":[-32768],\"bs\":[127,-128],\"formatted\":\"1800\"}", Quote.class);
        assertEquals(Integer.MAX_VALUE, q.weightGrams);
        assertEquals(Integer.MIN_VALUE, q.maxDeliveryDays);
        assertEquals(Long.MIN_VALUE, q.l);
        assertEquals(Long.MAX_VALUE, q.boxedLong);
        assertEquals(Short.MAX_VALUE, q.s);
        assertEquals(Short.MIN_VALUE, q.boxedShort);
        assertEquals(Byte.MIN_VALUE, q.b);
        assertEquals(Byte.MAX_VALUE, q.boxedByte);
        assertEquals(List.of(1), q.li);
        assertEquals(OptionalInt.of(100), q.oi);
        assertEquals(OptionalLong.of(0), q.ol);
        assertArrayEquals(new int[]{1, 25}, q.is);
        assertArrayEquals(new long[]{Long.MAX_VALUE}, q.ls);
        assertArrayEquals(new short[]{Short.MIN_VALUE}, q.ss);
        assertArrayEquals(new byte[]{127, -128}, q.bs);
        assertEquals(1800, q.formatted);
    }

    /** A {@code char} is read from the text of its value, as before: no number is narrowed into it. */
    @Test
    void aCharIsStillReadFromItsText() {
        Quote q = jsonb.fromJson("{\"c\":\"x\",\"boxedChar\":7}", Quote.class);
        assertEquals('x', q.c);
        assertEquals('7', q.boxedChar);
    }

    /** The leaves the generated bindings of a REST resource read through. */
    @ParameterizedTest
    @ValueSource(classes = {int.class, Integer.class, long.class, Long.class, short.class, Short.class, byte.class,
            Byte.class})
    void aLeafRefusesANumberOutOfRange(Class<?> type) {
        JsonbLeaf leaf = JsonbLeaf.of(type);
        try (var parser = Json.createParser(new StringReader("18446744073709553416"))) {
            assertThrows(JsonbException.class, () -> leaf.read(parser));
        }
        try (var parser = Json.createParser(new StringReader("12"))) {
            assertEquals(12L, ((Number) leaf.read(parser)).longValue());
        }
    }
}
