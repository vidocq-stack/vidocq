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

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code float} is written as the decimal value {@code Float.toString} gives, as a {@code BigDecimal}, wherever it
 * appears: a {@code float[]} widened each element to {@code double} ({@code 0.10000000149011612}) where a
 * {@code float} or a {@code Float} gave {@code 0.1}; a {@code NaN} or an infinity is refused as a {@code double} one
 * is (BUG-20261216-04).
 */
class FloatWritingTest {

    @SuppressWarnings("ArrayRecordComponent") // the arrays are what the test writes and reads back
    public record Holder(float f, Float boxed, float[] array, Float[] boxedArray, List<Float> list,
                         Map<String, Float> map) {}

    private static Jsonb jsonb;

    @BeforeAll
    static void create() {
        jsonb = JsonbBuilder.create();
    }

    @AfterAll
    static void close() throws Exception {
        jsonb.close();
    }

    @Test
    void aFloatEverywhereItAppears() {
        Holder holder = new Holder(0.1f, 0.1f, new float[] {0.1f, 1.0E10f}, new Float[] {0.1f},
                List.of(0.1f), Map.of("k", 0.1f));
        String json = jsonb.toJson(holder);
        assertEquals("{\"f\":0.1,\"boxed\":0.1,\"array\":[0.1,1.0E+10],\"boxedArray\":[0.1],\"list\":[0.1],"
                + "\"map\":{\"k\":0.1}}", json);
        Holder back = jsonb.fromJson(json, Holder.class);
        assertEquals(0.1f, back.f());
        assertEquals(0.1f, back.boxed());
        assertArrayEquals(new float[] {0.1f, 1.0E10f}, back.array());
        assertArrayEquals(new Float[] {0.1f}, back.boxedArray());
        assertEquals(List.of(0.1f), back.list());
        assertEquals(Map.of("k", 0.1f), back.map());
    }

    /** The decimal value {@code Float.toString} gives, written as a {@code BigDecimal}. */
    @Test
    void aFloatOfEveryMagnitude() {
        assertEquals("[1.0E+10,0.000010,16777216,0.0]", jsonb.toJson(new float[] {1e10f, 1e-5f, 16777216f, -0.0f}));
        assertEquals("[1.0E+10,0.000010,16777216,0.0]", jsonb.toJson(new Float[] {1e10f, 1e-5f, 16777216f, -0.0f}));
    }

    /** A {@code NaN} or an infinite float is refused as a {@code double} one is, with the same message. */
    @Test
    void aFloatThatJsonCannotHold() {
        for (float f : new float[] {Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            var asDouble = assertThrows(RuntimeException.class, () -> jsonb.toJson(new double[] {f}));
            var asFloats = assertThrows(RuntimeException.class, () -> jsonb.toJson(new float[] {f}));
            var asFloat = assertThrows(RuntimeException.class, () -> jsonb.toJson(new Float[] {f}));
            assertEquals(asDouble.getClass(), asFloats.getClass());
            assertEquals(asDouble.getMessage(), asFloats.getMessage());
            assertEquals(asDouble.getMessage(), asFloat.getMessage());
            assertTrue(asFloat.getMessage().contains("JSON does not allow NaN or Infinity"), asFloat::getMessage);
        }
    }

    @Test
    void aFloatArrayAsTheWholeDocument() {
        assertEquals("[0.1,-2.5,0.0]", jsonb.toJson(new float[] {0.1f, -2.5f, -0.0f}));
        assertEquals(jsonb.toJson(new Float[] {0.1f, -2.5f, -0.0f}), jsonb.toJson(new float[] {0.1f, -2.5f, -0.0f}));
    }
}
